/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import org.junit.Assert;
import org.junit.Test;
import tech.smartboot.ferry.core.config.ConfigLoader;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.core.route.Candidate;
import tech.smartboot.ferry.core.route.LatencyStats;
import tech.smartboot.ferry.core.route.ModelRouter;
import tech.smartboot.ferry.core.route.RouteDecision;
import tech.smartboot.ferry.core.config.ConfigStore;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 选路逻辑的裸测：不启服务、不发请求。
 * <p>
 * 之所以能这样测，是因为 {@link ModelRouter} 只读快照、只依赖延迟统计，
 * 不碰网络也不碰线程。
 */
public class ModelRouterTest {
    private static final String BASE_YAML = ""
            + "server:\n"
            + "  port: 18080\n"
            + "providers:\n"
            + "  - name: cheap\n"
            + "    base-url: http://127.0.0.1:19181\n"
            + "    models: [small-model]\n"
            + "    weight: 100\n"
            + "    price: {input: 0.1, output: 0.2}\n"
            + "  - name: strong\n"
            + "    base-url: http://127.0.0.1:19182\n"
            + "    models: [big-model]\n"
            + "    weight: 100\n"
            + "    price: {input: 10, output: 20}\n"
            + "routes:\n"
            + "  - name: fast-lane\n"
            + "    match:\n"
            + "      path: /v1/chat/completions\n"
            + "      model: auto\n"
            + "      header: {x-ferry-alias: fast}\n"
            + "    model: big-model\n"
            + "    strategy: priority\n"
            + "  - name: default\n"
            + "    match: {path: /v1/chat/completions, model: auto}\n"
            + "    model: auto\n"
            + "    strategy: %s\n"
            + "    fallback: [strong]\n";

    private static ModelRouter router(String strategy, LatencyStats latency) {
        FerryConfig config = ConfigLoader.load(String.format(BASE_YAML, strategy));
        return new ModelRouter(new ConfigStore(config), latency);
    }

    private static Map<String, String> headers(String... kv) {
        if (kv.length == 0) {
            return Collections.emptyMap();
        }
        Map<String, String> map = new HashMap<String, String>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put(kv[i], kv[i + 1]);
        }
        return map;
    }

    @Test
    public void costFirstPutsCheapestProviderFirst() {
        RouteDecision decision = router("cost-first", new LatencyStats())
                .decide("auto", "/v1/chat/completions", headers());
        List<Candidate> chain = decision.candidates();
        Assert.assertEquals("route=default strategy=cost-first target=auto",
                "route=" + decision.routeName() + " strategy=" + decision.strategy()
                        + " target=" + decision.targetModel());
        Assert.assertEquals("cheap/small-model", chain.get(0).toString());
        Assert.assertEquals("strong/big-model", chain.get(1).toString());
    }

    @Test
    public void concreteModelOnlyGoesToProviderThatDeclaresIt() {
        RouteDecision decision = router("cost-first", new LatencyStats())
                .decide("big-model", "/v1/chat/completions", headers());
        Assert.assertNull("没有匹配到任何路由时是直连模式", decision.route());
        Assert.assertEquals(1, decision.candidates().size());
        Assert.assertEquals("strong/big-model", decision.candidates().get(0).toString());
    }

    @Test
    public void unknownModelIsEmptyInsteadOfSilentlyRouted() {
        RouteDecision decision = router("cost-first", new LatencyStats())
                .decide("no-such-model", "/v1/chat/completions", headers());
        Assert.assertTrue(decision.isEmpty());
    }

    @Test
    public void headerRouteWinsWhenListedFirst() {
        RouteDecision decision = router("cost-first", new LatencyStats())
                .decide("auto", "/v1/chat/completions", headers("x-ferry-alias", "fast"));
        Assert.assertEquals("fast-lane", decision.routeName());
        Assert.assertEquals("big-model", decision.targetModel());
        Assert.assertEquals("strong/big-model", decision.candidates().get(0).toString());
    }

    @Test
    public void latencyFirstPrefersProviderWithSmallerTtft() {
        LatencyStats latency = new LatencyStats();
        // 先给 cheap 记一个 300ms 的首字，strong 记 20ms
        latency.observe("cheap|small-model", 300L * 1000 * 1000);
        latency.observe("strong|big-model", 20L * 1000 * 1000);

        RouteDecision decision = router("latency-first", latency)
                .decide("auto", "/v1/chat/completions", headers());
        Assert.assertEquals("strong/big-model", decision.candidates().get(0).toString());
    }

    @Test
    public void latencyFirstTriesUnknownCandidateOnce() {
        LatencyStats latency = new LatencyStats();
        latency.observe("strong|big-model", 20L * 1000 * 1000);
        // cheap 没有任何数据，应该被排在已知更快的 strong 之前，先跑一次攒样本
        RouteDecision decision = router("latency-first", latency)
                .decide("auto", "/v1/chat/completions", headers());
        Assert.assertEquals("cheap/small-model", decision.candidates().get(0).toString());
    }

    @Test
    public void fallbackIsAppendedOnceAndCapped() {
        RouteDecision decision = router("cost-first", new LatencyStats())
                .decide("auto", "/v1/chat/completions", headers());
        // fallback [strong] 已经在候选里（自动别名会展开全部 provider），不能重复追加
        Assert.assertEquals(2, decision.candidates().size());
        Assert.assertEquals("cheap/small-model", decision.candidates().get(0).toString());
    }

    @Test
    public void canaryBucketIsStableForSameUser() {
        ModelRouter router = router("canary", new LatencyStats());
        String first = router.decide("auto", "/v1/chat/completions", headers("x-ferry-user", "tenant-a"))
                .candidates().get(0).toString();
        for (int i = 0; i < 20; i++) {
            String again = router.decide("auto", "/v1/chat/completions", headers("x-ferry-user", "tenant-a"))
                    .candidates().get(0).toString();
            Assert.assertEquals("同一分桶键必须稳定命中同一 provider", first, again);
        }
    }
}

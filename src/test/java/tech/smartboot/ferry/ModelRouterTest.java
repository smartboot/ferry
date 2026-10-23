/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import org.junit.Assert;
import org.junit.Test;
import tech.smartboot.ferry.core.config.ConfigLoader;
import tech.smartboot.ferry.core.config.ConfigStore;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.core.route.Candidate;
import tech.smartboot.ferry.core.route.LatencyStats;
import tech.smartboot.ferry.core.route.ModelRouter;
import tech.smartboot.ferry.core.route.RouteDecision;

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
            + "providers:\n"
            + "  - name: cheap\n"
            + "    base-url: http://127.0.0.1:19181\n"
            + "  - name: strong\n"
            + "    base-url: http://127.0.0.1:19182\n"
            + "models:\n"
            + "  - name: auto\n"
            + "    strategy: %s\n"
            + "    fallback: [big-model]\n"
            + "    variants:\n"
            + "      - provider: cheap\n"
            + "        model: small-model\n"
            + "      - provider: strong\n"
            + "        model: big-model\n"
            + "  - name: big-model\n"
            + "    variants:\n"
            + "      - provider: strong\n";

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
    public void priorityKeepsVariantConfigOrder() {
        RouteDecision decision = router("priority", new LatencyStats())
                .decide("auto", headers());
        Assert.assertEquals("model=auto strategy=priority",
                "model=" + decision.model() + " strategy=" + decision.strategy());
        List<Candidate> chain = decision.candidates();
        Assert.assertEquals("priority 保持配置顺序", "cheap/small-model", chain.get(0).toString());
        Assert.assertEquals("strong/big-model", chain.get(1).toString());
    }

    /**
     * 一个模型名关联多个 provider 是这套配置的核心：big-model 的变体池就是它的候选链。
     */
    @Test
    public void singleVariantModelGoesToItsProvider() {
        RouteDecision decision = router("priority", new LatencyStats())
                .decide("big-model", headers());
        Assert.assertEquals(1, decision.candidates().size());
        Assert.assertEquals("strong/big-model", decision.candidates().get(0).toString());
    }

    @Test
    public void unknownModelIsEmptyInsteadOfSilentlyRouted() {
        RouteDecision decision = router("priority", new LatencyStats())
                .decide("no-such-model", headers());
        Assert.assertTrue(decision.isEmpty());
    }

    @Test
    public void latencyFirstPrefersVariantWithSmallerTtft() {
        LatencyStats latency = new LatencyStats();
        // 先给 cheap 记一个 300ms 的首字，strong 记 20ms
        latency.observe("cheap|small-model", 300L * 1000 * 1000);
        latency.observe("strong|big-model", 20L * 1000 * 1000);

        RouteDecision decision = router("latency-first", latency)
                .decide("auto", headers());
        Assert.assertEquals("strong/big-model", decision.candidates().get(0).toString());
    }

    @Test
    public void latencyFirstTriesUnknownVariantOnce() {
        LatencyStats latency = new LatencyStats();
        latency.observe("strong|big-model", 20L * 1000 * 1000);
        // cheap 没有任何数据，应该被排在已知更快的 strong 之前，先跑一次攒样本
        RouteDecision decision = router("latency-first", latency)
                .decide("auto", headers());
        Assert.assertEquals("cheap/small-model", decision.candidates().get(0).toString());
    }

    /**
     * fallback 引用的 big-model 解析出的变体已在候选里（strong/big-model），不能重复追加。
     */
    @Test
    public void fallbackIsDedupedAgainstVariants() {
        RouteDecision decision = router("priority", new LatencyStats())
                .decide("auto", headers());
        Assert.assertEquals(2, decision.candidates().size());
        Assert.assertEquals("cheap/small-model", decision.candidates().get(0).toString());
    }

    /**
     * fallback 追加的候选最多 3 跳：即使 fallback 模型的变体池再大，链尾也到此为止。
     */
    @Test
    public void fallbackHopsAreCappedAtThree() {
        String yaml = ""
                + "providers:\n"
                + "  - name: p1\n"
                + "    base-url: http://127.0.0.1:19181\n"
                + "  - name: p2\n"
                + "    base-url: http://127.0.0.1:19182\n"
                + "  - name: p3\n"
                + "    base-url: http://127.0.0.1:19183\n"
                + "  - name: p4\n"
                + "    base-url: http://127.0.0.1:19184\n"
                + "models:\n"
                + "  - name: entry\n"
                + "    variants:\n"
                + "      - provider: p1\n"
                + "    fallback: [spare]\n"
                + "  - name: spare\n"
                + "    variants:\n"
                + "      - provider: p2\n"
                + "      - provider: p3\n"
                + "      - provider: p4\n"
                + "      - provider: p1\n";
        RouteDecision decision = new ModelRouter(
                new ConfigStore(ConfigLoader.load(yaml)), new LatencyStats())
                .decide("entry", headers());
        // entry 自身 1 个变体 + fallback 最多追加 3 跳 = 4；p1/spare 在 3 跳用完之后挤不进来
        Assert.assertEquals(4, decision.candidates().size());
        Assert.assertEquals("p1/entry", decision.candidates().get(0).toString());
        Assert.assertEquals("p2/spare", decision.candidates().get(1).toString());
        Assert.assertEquals("p3/spare", decision.candidates().get(2).toString());
        Assert.assertEquals("p4/spare", decision.candidates().get(3).toString());
    }

    @Test
    public void canaryBucketIsStableForSameUser() {
        ModelRouter router = router("canary", new LatencyStats());
        String first = router.decide("auto", headers("x-ferry-user", "tenant-a"))
                .candidates().get(0).toString();
        for (int i = 0; i < 20; i++) {
            String again = router.decide("auto", headers("x-ferry-user", "tenant-a"))
                    .candidates().get(0).toString();
            Assert.assertEquals("同一分桶键必须稳定命中同一变体", first, again);
        }
    }
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import org.junit.Assert;
import org.junit.Test;
import tech.smartboot.ferry.core.config.ConfigLoader;
import tech.smartboot.ferry.core.config.ModelApiConfig;
import tech.smartboot.ferry.core.route.Candidate;
import tech.smartboot.ferry.core.route.ModelRouter;
import tech.smartboot.ferry.core.route.RouteDecision;

import java.util.List;

/**
 * 选路逻辑的裸测：不启服务、不发请求。
 * <p>
 * 之所以能这样测，是因为 {@link ModelRouter} 是纯函数——只读模型 API 配置，不碰网络也不碰线程。
 */
public class ModelRouterTest {
    /**
     * weight 全 0 时主选退化为配置顺序第一个，降级序也保持配置顺序——测试需要确定性时靠它。
     */
    private static final String BASE_YAML = ""
            + "services:\n"
            + "  - name: cheap\n"
            + "    base-url: http://127.0.0.1:19181\n"
            + "  - name: strong\n"
            + "    base-url: http://127.0.0.1:19182\n"
            + "model-apis:\n"
            + "  - name: chat\n"
            + "    fallback:\n"
            + "      - service: strong\n"
            + "        model: big-model\n"
            + "    models:\n"
            + "      - name: auto\n"
            + "        providers:\n"
            + "          - service: cheap\n"
            + "            model: small-model\n"
            + "            weight: 0\n"
            + "          - service: strong\n"
            + "            model: big-model\n"
            + "            weight: 0\n"
            + "      - name: big-model\n"
            + "        providers:\n"
            + "          - service: strong\n";

    private static ModelApiConfig api(String yaml) {
        return ConfigLoader.load(yaml).modelApis().get(0);
    }

    @Test
    public void modelMatchExpandsVariantPool() {
        ModelRouter router = new ModelRouter();
        RouteDecision decision = router.decide(api(BASE_YAML), "auto");
        Assert.assertEquals("api=chat model=auto",
                "api=" + decision.api() + " model=" + decision.model());
        List<Candidate> chain = decision.candidates();
        Assert.assertEquals(2, chain.size());
        Assert.assertEquals("cheap/small-model", chain.get(0).toString());
        Assert.assertEquals("strong/big-model", chain.get(1).toString());
    }

    /**
     * 一个模型名关联多个 provider 是这套配置的核心：候选链就是变体池的降级序。
     */
    @Test
    public void singleVariantModelGoesToItsService() {
        RouteDecision decision = new ModelRouter().decide(api(BASE_YAML), "big-model");
        Assert.assertEquals(1, decision.candidates().size());
        Assert.assertEquals("strong/big-model", decision.candidates().get(0).toString());
    }

    @Test
    public void unknownModelIsEmptyInsteadOfSilentlyRouted() {
        RouteDecision decision = new ModelRouter().decide(api(BASE_YAML), "no-such-model");
        Assert.assertTrue(decision.isEmpty());
    }

    /**
     * fallback 引用的变体已在候选里（strong/big-model），不能重复追加。
     */
    @Test
    public void fallbackIsDedupedAgainstVariants() {
        RouteDecision decision = new ModelRouter().decide(api(BASE_YAML), "auto");
        Assert.assertEquals(2, decision.candidates().size());
    }

    @Test
    public void fallbackModelOmittedMeansRequestModel() {
        String yaml = ""
                + "services:\n"
                + "  - name: a\n"
                + "    base-url: http://127.0.0.1:19181\n"
                + "  - name: b\n"
                + "    base-url: http://127.0.0.1:19182\n"
                + "model-apis:\n"
                + "  - name: chat\n"
                + "    fallback:\n"
                + "      - service: b\n"
                + "    models:\n"
                + "      - name: m\n"
                + "        providers:\n"
                + "          - service: a\n";
        RouteDecision decision = new ModelRouter().decide(api(yaml), "m");
        Assert.assertEquals("fallback 省略 model = 沿用请求的模型名",
                "b/m", decision.candidates().get(1).toString());
    }

    /**
     * fallback 追加的候选最多 3 跳：即使 fallback 声明得再多，链尾也到此为止。
     */
    @Test
    public void fallbackHopsAreCappedAtThree() {
        String yaml = ""
                + "services:\n"
                + "  - name: p1\n"
                + "    base-url: http://127.0.0.1:19181\n"
                + "  - name: p2\n"
                + "    base-url: http://127.0.0.1:19182\n"
                + "  - name: p3\n"
                + "    base-url: http://127.0.0.1:19183\n"
                + "  - name: p4\n"
                + "    base-url: http://127.0.0.1:19184\n"
                + "model-apis:\n"
                + "  - name: chat\n"
                + "    fallback:\n"
                + "      - service: p2\n"
                + "      - service: p3\n"
                + "      - service: p4\n"
                + "      - service: p1\n"
                + "    models:\n"
                + "      - name: entry\n"
                + "        providers:\n"
                + "          - service: p1\n";
        RouteDecision decision = new ModelRouter().decide(api(yaml), "entry");
        // entry 自身 1 个变体 + fallback 最多追加 3 跳 = 4；p1/entry 已在池里也被 p1 兜底去重
        Assert.assertEquals(4, decision.candidates().size());
        Assert.assertEquals("p1/entry", decision.candidates().get(0).toString());
        Assert.assertEquals("p2/entry", decision.candidates().get(1).toString());
        Assert.assertEquals("p3/entry", decision.candidates().get(2).toString());
        Assert.assertEquals("p4/entry", decision.candidates().get(3).toString());
    }

    @Test
    public void weightedPrimaryIsAlwaysFromThePool() {
        String yaml = BASE_YAML.replace("weight: 0", "weight: 100");
        ModelRouter router = new ModelRouter();
        for (int i = 0; i < 20; i++) {
            RouteDecision decision = router.decide(api(yaml), "auto");
            String primary = decision.candidates().get(0).toString();
            Assert.assertTrue("主选必须来自变体池: " + primary,
                    "cheap/small-model".equals(primary) || "strong/big-model".equals(primary));
            Assert.assertEquals("池里的变体一个都不能丢", 2, decision.candidates().size());
        }
    }
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

import org.junit.Assert;
import org.junit.Test;
import tech.smartboot.ferry.core.config.ConfigLoader;
import tech.smartboot.ferry.core.config.ModelApiConfig;
import tech.smartboot.ferry.core.route.Candidate;

import java.util.List;

/**
 * 选路逻辑的裸测：不启服务、不发请求。
 * <p>
 * 之所以能这样测，是因为 {@code ApiRoute#decide} 是纯函数——只读模型 API 配置，
 * 不碰网络也不碰线程（转发引擎传 null 即可，decide 不会用到它）。
 */
public class ApiRouteTest {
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

    private static List<Candidate> decide(String yaml, String model) {
        ModelApiConfig api = ConfigLoader.load(yaml).modelApis().get(0);
        return new ModelApiHandler(null, api).decide(model);
    }

    @Test
    public void modelMatchExpandsVariantPool() {
        List<Candidate> chain = decide(BASE_YAML, "auto");
        Assert.assertEquals(2, chain.size());
        Assert.assertEquals("cheap/small-model", chain.get(0).toString());
        Assert.assertEquals("strong/big-model", chain.get(1).toString());
    }

    /**
     * 一个模型名关联多个 provider 是这套配置的核心：候选链就是变体池的降级序。
     */
    @Test
    public void singleVariantModelGoesToItsService() {
        List<Candidate> chain = decide(BASE_YAML, "big-model");
        Assert.assertEquals(1, chain.size());
        Assert.assertEquals("strong/big-model", chain.get(0).toString());
    }

    @Test
    public void unknownModelIsEmptyInsteadOfSilentlyRouted() {
        List<Candidate> chain = decide(BASE_YAML, "no-such-model");
        Assert.assertTrue(chain.isEmpty());
    }

    /**
     * fallback 引用的变体已在候选里（strong/big-model），不能重复追加。
     */
    @Test
    public void fallbackIsDedupedAgainstVariants() {
        List<Candidate> chain = decide(BASE_YAML, "auto");
        Assert.assertEquals(2, chain.size());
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
        List<Candidate> chain = decide(yaml, "m");
        Assert.assertEquals("fallback 省略 model = 沿用请求的模型名",
                "b/m", chain.get(1).toString());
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
        List<Candidate> chain = decide(yaml, "entry");
        // entry 自身 1 个变体 + fallback 最多追加 3 跳 = 4；p1/entry 已在池里也被 p1 兜底去重
        Assert.assertEquals(4, chain.size());
        Assert.assertEquals("p1/entry", chain.get(0).toString());
        Assert.assertEquals("p2/entry", chain.get(1).toString());
        Assert.assertEquals("p3/entry", chain.get(2).toString());
        Assert.assertEquals("p4/entry", chain.get(3).toString());
    }

    @Test
    public void weightedPrimaryIsAlwaysFromThePool() {
        String yaml = BASE_YAML.replace("weight: 0", "weight: 100");
        for (int i = 0; i < 20; i++) {
            List<Candidate> chain = decide(yaml, "auto");
            String primary = chain.get(0).toString();
            Assert.assertTrue("主选必须来自变体池: " + primary,
                    "cheap/small-model".equals(primary) || "strong/big-model".equals(primary));
            Assert.assertEquals("池里的变体一个都不能丢", 2, chain.size());
        }
    }
}

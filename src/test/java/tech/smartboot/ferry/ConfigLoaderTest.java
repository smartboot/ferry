/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import org.junit.Assert;
import org.junit.Test;
import tech.smartboot.ferry.core.config.ConfigException;
import tech.smartboot.ferry.core.config.ConfigLoader;
import tech.smartboot.ferry.core.config.FerryConfig;

/**
 * 配置加载的底线：**错就启动失败**，不允许带着可疑配置跑起来。
 */
public class ConfigLoaderTest {
    private static final String MINIMAL = ""
            + "providers:\n"
            + "  - name: only\n"
            + "    base-url: http://127.0.0.1:19181/v1\n"
            + "models:\n"
            + "  - name: m1\n"
            + "    variants:\n"
            + "      - provider: only\n";

    @Test
    public void minimalConfigLoads() {
        FerryConfig config = ConfigLoader.load(MINIMAL);
        Assert.assertEquals(1, config.providers().size());
        Assert.assertEquals(1, config.models().size());
        Assert.assertEquals("变体省略 model 时，上游模型名与模型条目同名",
                "m1", config.model("m1").variants().get(0).upstreamModel());
    }

    @Test
    public void serverSectionBelongsToFeatYaml() {
        String yaml = "server:\n  port: 18080\n" + MINIMAL;
        try {
            ConfigLoader.load(yaml);
            Assert.fail("ferry.yaml 出现 server 段应当导致启动失败");
        } catch (ConfigException e) {
            Assert.assertTrue("错误信息要指向 feat.yaml: " + e.getMessage(),
                    e.getMessage().contains("feat.yaml"));
        }
    }

    /**
     * 旧结构的 routes 段。路由策略现在配在模型条目上，routes 留着会被静默忽略。
     */
    @Test
    public void routesSectionIsRejected() {
        String yaml = MINIMAL + "routes:\n  - name: legacy\n";
        try {
            ConfigLoader.load(yaml);
            Assert.fail("ferry.yaml 出现 routes 段应当导致启动失败");
        } catch (ConfigException e) {
            Assert.assertTrue("错误信息要指向 models: " + e.getMessage(),
                    e.getMessage().contains("models"));
        }
    }

    /**
     * 字段名拼错必须报错。{@code time-out} 不会被识别成 timeout，
     * 静默走默认值的结果是"超时配置看起来改了，实际没改"。
     */
    @Test
    public void unknownProviderFieldFailsFast() {
        String yaml = MINIMAL.replace("    base-url: http://127.0.0.1:19181/v1\n",
                "    base-url: http://127.0.0.1:19181/v1\n    time-out: 5s\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("未知字段应当导致启动失败");
        } catch (ConfigException e) {
            Assert.assertTrue("错误信息要指出是哪个字段: " + e.getMessage(),
                    e.getMessage().contains("time-out"));
        }
    }

    @Test
    public void unknownVariantFieldFailsFast() {
        String yaml = MINIMAL.replace("      - provider: only\n",
                "      - provider: only\n        wight: 50\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("变体里的未知字段应当导致启动失败");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("wight"));
        }
    }

    @Test
    public void variantWithUndefinedProviderFailsFast() {
        String yaml = MINIMAL.replace("      - provider: only\n", "      - provider: ghost\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("变体引用未定义的 provider 应当报错");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("ghost"));
        }
    }

    @Test
    public void fallbackToUndefinedModelFailsFast() {
        String yaml = MINIMAL.replace("  - name: m1\n", "  - name: m1\n    fallback: [ghost]\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("fallback 指向未定义的模型应当报错");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("ghost"));
        }
    }

    @Test
    public void unknownStrategyFailsFast() {
        String yaml = MINIMAL.replace("  - name: m1\n", "  - name: m1\n    strategy: cost-fist\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("拼错的 strategy 应当报错，而不是静默按默认策略跑");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("cost-fist"));
        }
    }

    @Test
    public void emptyVariantsFailsFast() {
        String yaml = MINIMAL.replace("      - provider: only\n", "");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("没有变体的模型应当报错");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("variants"));
        }
    }

    /**
     * 同一个 provider 用同一个模型名给一个模型提供两个变体没有意义（选路结果完全相同），
     * 多半是配置复制粘贴错了。
     */
    @Test
    public void duplicateVariantFailsFast() {
        String yaml = MINIMAL.replace("      - provider: only\n",
                "      - provider: only\n      - provider: only\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("重复变体应当报错");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("重复"));
        }
    }
}

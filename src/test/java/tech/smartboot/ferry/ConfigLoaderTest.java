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
import tech.smartboot.ferry.core.config.ModelApiConfig;

/**
 * 配置加载的底线：**错就启动失败**，不允许带着可疑配置跑起来。
 */
public class ConfigLoaderTest {
    private static final String MINIMAL = ""
            + "services:\n"
            + "  - name: only\n"
            + "    base-url: http://127.0.0.1:19181/v1\n"
            + "model-apis:\n"
            + "  - name: chat\n"
            + "    models:\n"
            + "      - name: m1\n"
            + "        providers:\n"
            + "          - service: only\n";

    @Test
    public void minimalConfigLoads() {
        FerryConfig config = ConfigLoader.load(MINIMAL);
        Assert.assertEquals(1, config.services().size());
        Assert.assertEquals(1, config.modelApis().size());
        ModelApiConfig api = config.modelApis().get(0);
        Assert.assertEquals("base-path 省略时是根入口 /", "", api.basePath());
        Assert.assertEquals("变体省略 model 时，上游模型名与模型条目同名",
                "m1", api.model("m1").variants().get(0).upstreamModel());
        Assert.assertFalse("api-keys 省略 = 不鉴权", api.authEnabled());
    }

    // ------------------------------------------------------------------ 消费者鉴权

    @Test
    public void apiKeysAreLoaded() {
        String yaml = MINIMAL + ""
                + "    api-keys:\n"
                + "      - sk-first\n"
                + "      - sk-second\n";
        ModelApiConfig api = ConfigLoader.load(yaml).modelApis().get(0);
        Assert.assertTrue(api.authEnabled());
        Assert.assertEquals(2, api.apiKeys().size());
    }

    @Test
    public void duplicateApiKeyFailsFast() {
        String yaml = MINIMAL + ""
                + "    api-keys:\n"
                + "      - sk-dup-1234\n"
                + "      - sk-dup-1234\n";
        try {
            ConfigLoader.load(yaml);
            Assert.fail("重复 api-key 应当报错");
        } catch (ConfigException e) {
            Assert.assertTrue("错误信息要指认重复条目: " + e.getMessage(),
                    e.getMessage().contains("api-keys"));
            Assert.assertFalse("错误信息不能泄露 key 全文: " + e.getMessage(),
                    e.getMessage().contains("sk-dup-1234"));
        }
    }

    // ------------------------------------------------------------------ 路径唯一性

    @Test
    public void duplicateBasePathFailsFast() {
        String yaml = MINIMAL + ""
                + "  - name: another\n"
                + "    models:\n"
                + "      - name: m2\n"
                + "        providers:\n"
                + "          - service: only\n";
        try {
            ConfigLoader.load(yaml);
            Assert.fail("两个根入口应当报错（路径唯一性）");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("base-path"));
        }
    }

    // ------------------------------------------------------------------ 废弃段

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

    @Test
    public void legacyProvidersSectionIsRejected() {
        String yaml = MINIMAL.replace("services:", "providers:").replace("service: only", "provider: only");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("旧 providers 段应当导致启动失败");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("services"));
        }
    }

    @Test
    public void legacyModelsSectionIsRejected() {
        // 整行删掉 "  - name: chat"：只删 "name: chat" 会留下悬挂的 "  - "，YAML 本身解析失败，
        // 测的就不是"废弃段被拒"而是语法错误了
        String yaml = MINIMAL.replace("model-apis:", "models:").replace("  - name: chat\n", "");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("顶层 models 段应当导致启动失败");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("model-apis"));
        }
    }

    @Test
    public void nonPositiveProviderTimeoutFailsFast() {
        String yaml = MINIMAL.replace("    base-url: http://127.0.0.1:19181/v1\n",
                "    base-url: http://127.0.0.1:19181/v1\n    timeout: 0s\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("非正数 timeout 应当导致启动失败");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("timeout"));
        }
    }

    @Test
    public void invalidProviderTimeoutFailsFast() {
        String yaml = MINIMAL.replace("    base-url: http://127.0.0.1:19181/v1\n",
                "    base-url: http://127.0.0.1:19181/v1\n    timeout: someday\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("非法 timeout 格式应当导致启动失败");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("timeout"));
        }
    }

    @Test
    public void nonPositiveProviderConcurrencyFailsFast() {
        String yaml = MINIMAL.replace("    base-url: http://127.0.0.1:19181/v1\n",
                "    base-url: http://127.0.0.1:19181/v1\n    max-concurrency: 0\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("非正数 max-concurrency 应当导致启动失败");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("max-concurrency"));
        }
    }

    // ------------------------------------------------------------------ 字段校验

    /**
     * 字段名拼错必须报错。静默走默认值的结果是"配置看起来改了，实际没改"。
     */
    @Test
    public void unknownServiceFieldFailsFast() {
        String yaml = MINIMAL.replace("    base-url: http://127.0.0.1:19181/v1\n",
                "    base-url: http://127.0.0.1:19181/v1\n    time-out: 5s\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("未知字段应当导致启动失败");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("time-out"));
        }
    }

    @Test
    public void unknownVariantFieldFailsFast() {
        String yaml = MINIMAL.replace("          - service: only\n",
                "          - service: only\n            wight: 50\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("变体里的未知字段应当导致启动失败");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("wight"));
        }
    }

    @Test
    public void variantWithUndefinedServiceFailsFast() {
        String yaml = MINIMAL.replace("          - service: only\n", "          - service: ghost\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("变体引用未定义的 service 应当报错");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("ghost"));
        }
    }

    @Test
    public void fallbackWithUndefinedServiceFailsFast() {
        String yaml = MINIMAL.replace("  - name: chat\n", "  - name: chat\n    fallback:\n      - service: ghost\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("fallback 引用未定义的 service 应当报错");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("ghost"));
        }
    }

    @Test
    public void allZeroProviderWeightsFailFast() {
        String yaml = MINIMAL.replace("          - service: only\\n",
                "          - service: only\\n            weight: 0\\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("至少一个 Provider 权重大于 0");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("weight 大于 0"));
        }
    }

    @Test
    public void emptyProvidersFailsFast() {
        String yaml = MINIMAL.replace("          - service: only\n", "");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("没有变体的模型应当报错");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("providers"));
        }
    }

    /**
     * 同一个服务用同一个模型名给一个模型提供两个变体没有意义（选路结果完全相同），
     * 多半是配置复制粘贴错了。
     */
    @Test
    public void duplicateVariantFailsFast() {
        String yaml = MINIMAL.replace("          - service: only\n",
                "          - service: only\n          - service: only\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("重复变体应当报错");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("重复"));
        }
    }

    @Test
    public void duplicateModelNameFailsFast() {
        String yaml = ""
                + "services:\n"
                + "  - name: only\n"
                + "    base-url: http://127.0.0.1:19181/v1\n"
                + "model-apis:\n"
                + "  - name: chat\n"
                + "    models:\n"
                + "      - name: m1\n"
                + "        providers:\n"
                + "          - service: only\n"
                + "      - name: m1\n"
                + "        providers:\n"
                + "          - service: only\n";
        try {
            ConfigLoader.load(yaml);
            Assert.fail("同名模型条目应当报错");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("重复"));
        }
    }
}

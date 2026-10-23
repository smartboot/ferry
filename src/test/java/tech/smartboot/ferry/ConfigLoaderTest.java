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
            + "    models: [m1]\n"
            + "routes:\n"
            + "  - name: default\n"
            + "    match: {path: /v1/chat/completions, model: auto}\n"
            + "    model: auto\n";

    @Test
    public void minimalConfigLoads() {
        FerryConfig config = ConfigLoader.load(MINIMAL);
        Assert.assertEquals(1, config.providers().size());
        Assert.assertEquals(1, config.routes().size());
    }

    /**
     * server 段属于 feat.yaml。留在 ferry.yaml 会被静默忽略，
     * 用户以为改了端口实际没改——必须启动失败并指路。
     */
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
     * 字段名拼错必须报错。{@code time-out} 不会被识别成 timeout，
     * 静默走默认值的结果是"超时配置看起来改了，实际没改"。
     */
    @Test
    public void unknownProviderFieldFailsFast() {
        String yaml = MINIMAL.replace("    models: [m1]\n", "    models: [m1]\n    time-out: 5s\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("未知字段应当导致启动失败");
        } catch (ConfigException e) {
            Assert.assertTrue("错误信息要指出是哪个字段: " + e.getMessage(),
                    e.getMessage().contains("time-out"));
        }
    }

    @Test
    public void unknownMatchFieldFailsFast() {
        String yaml = MINIMAL.replace("match: {path: /v1/chat/completions, model: auto}",
                "match: {path: /v1/chat/completions, models: auto}");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("match 段写成 models 应当报错");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("models"));
        }
    }

    @Test
    public void fallbackToUndefinedProviderFailsFast() {
        String yaml = MINIMAL.replace("    model: auto\n", "    model: auto\n    fallback: [ghost]\n");
        try {
            ConfigLoader.load(yaml);
            Assert.fail("fallback 指向不存在的 provider 应当报错");
        } catch (ConfigException e) {
            Assert.assertTrue(e.getMessage().contains("ghost"));
        }
    }
}

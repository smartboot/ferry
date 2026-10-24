/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import tech.smartboot.feat.cloud.CloudOptions;
import tech.smartboot.feat.cloud.FeatCloud;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpServer;
import tech.smartboot.ferry.core.config.ConfigException;
import tech.smartboot.ferry.core.config.ConfigLoader;
import tech.smartboot.ferry.core.config.ConfigStore;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.core.config.ModelApiConfig;
import tech.smartboot.ferry.core.config.ModelConfig;
import tech.smartboot.ferry.core.config.ServiceConfig;
import tech.smartboot.ferry.core.config.VariantConfig;
import tech.smartboot.ferry.core.route.ModelRouter;
import tech.smartboot.ferry.server.proxy.ChatProxy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.function.Consumer;

/**
 * 启动入口。M1 只有一条主链路：<b>数据面转发 + 模型路由</b>。
 * <p>
 * 鉴权 / 配额 / 缓存 / 内容安全 / 审计 / 管理面全部留空，等主链路跑通再接。
 * 装配分三块，别混在一起：
 * <ul>
 *   <li>{@code server.*}：路由与控制器（Feat Cloud 负责进程、路由、Bean）；</li>
 *   <li>{@code core.*}：配置快照与选路决策，纯内存、可裸测；</li>
 *   <li>{@code provider.*}：上游连接与转发。</li>
 * </ul>
 */
public final class Ferry {
    private static final Logger LOGGER = LoggerFactory.getLogger(Ferry.class);

    private final FerryConfig config;
    private final HttpServer server;

    private Ferry(FerryConfig config, HttpServer server) {
        this.config = config;
        this.server = server;
    }

    public static void main(String[] args) {
        Path configPath = resolveConfigPath(args);
        if (!Files.exists(configPath)) {
            System.err.println("[ferry] 配置文件不存在: " + configPath.toAbsolutePath());
            System.exit(2);
        }
        try {
            Ferry ferry = start(ConfigLoader.loadFile(configPath));
            ferry.printSummary(configPath);
        } catch (ConfigException e) {
            System.err.println("[ferry] 配置错误: " + e.getMessage());
            System.exit(2);
        } catch (Throwable t) {
            System.err.println("[ferry] 启动失败: " + t.getMessage());
            t.printStackTrace();
            System.exit(1);
        }
    }

    /**
     * 供测试复用：同一份装配逻辑，测的就是线上跑的东西。监听地址由 feat.yaml 决定。
     */
    public static Ferry start(FerryConfig config) throws Exception {
        return start(config, -1);
    }

    /**
     * 测试需要避开 feat.yaml 里的常驻端口（8080），在这里注入。
     */
    static Ferry start(FerryConfig config, int port) throws Exception {
        ConfigStore store = new ConfigStore(config);
        ModelRouter router = new ModelRouter();
        final ChatProxy proxy = new ChatProxy(store, router);

        HttpServer server = FeatCloud.cloudServer(new Consumer<CloudOptions>() {
            @Override
            public void accept(CloudOptions opt) {
                opt.setPackages("tech.smartboot.ferry");
                // 异步对象以外部 Bean 的形式交给容器，@Autowired 按字段名取
                opt.registerBean("configStore", store);
                opt.registerBean("chatProxy", proxy);
            }
        });

        // FeatCloud 自己挂了 application.destroy() 的钩子，这里只追加，不覆盖
        final Runnable cloudHook = server.options().shutdownHook();
        server.options().shutdownHook(new Runnable() {
            @Override
            public void run() {
                if (cloudHook != null) {
                    try {
                        cloudHook.run();
                    } catch (Throwable t) {
                        LOGGER.error("应用上下文销毁失败: {}", t.getMessage(), t);
                    }
                }
            }
        });

        // 监听地址来自 feat.yaml 的 server 段（AOT 编译期烘进 FeatApplication）
        if (port > 0) {
            server.options().port(port);
        }
        server.listen();
        return new Ferry(config, server);
    }

    public void stop() {
        try {
            server.options().shutdownHook().run();
        } catch (Throwable t) {
            LOGGER.warn("停止失败: {}", t.getMessage());
        }
    }

    private static Path resolveConfigPath(String[] args) {
        // 两种写法都收：java -jar ferry.jar conf/ferry.yaml / --config conf/ferry.yaml
        if (args.length > 1 && "--config".equals(args[0])) {
            return Paths.get(args[1]);
        }
        if (args.length > 0 && !args[0].startsWith("-")) {
            return Paths.get(args[0]);
        }
        String env = System.getenv("FERRY_CONFIG");
        return Paths.get(env == null || env.isEmpty() ? "conf/ferry.yaml" : env);
    }

    /**
     * 启动时把"谁会被路由到哪里"直接打出来。
     * 路由错配是这类网关最常见的事故，让它在启动日志里就能被看见。
     */
    private void printSummary(Path configPath) {
        System.out.println();
        System.out.println("  Ferry 0.1.0  (data plane, feat-cloud " + featVersion() + ")");
        System.out.println("  config   : " + configPath.toAbsolutePath());
        System.out.println("  listen   : http://" + server.options().getHost() + ":" + server.options().getPort());
        System.out.println("  services : " + config.services().size());
        for (ServiceConfig service : config.services().values()) {
            System.out.println("    " + service.name() + "  " + service.baseUrl());
        }
        System.out.println("  model-apis: " + config.modelApis().size());
        for (ModelApiConfig api : config.modelApis()) {
            System.out.println("    " + api.name() + "  base-path="
                    + (api.basePath().isEmpty() ? "/" : api.basePath())
                    + (api.firstTokenTimeoutMs() > 0 ? "  first-token-timeout=" + api.firstTokenTimeoutMs() + "ms" : ""));
            for (ModelConfig model : api.models()) {
                StringBuilder variants = new StringBuilder();
                for (VariantConfig variant : model.variants()) {
                    if (variants.length() > 0) {
                        variants.append(", ");
                    }
                    variants.append(variant);
                }
                System.out.println("      " + model.name() + "  <- " + variants);
            }
        }
        System.out.println();
    }

    private static String featVersion() {
        String v = tech.smartboot.feat.Feat.VERSION;
        return v == null ? "dev" : v;
    }
}

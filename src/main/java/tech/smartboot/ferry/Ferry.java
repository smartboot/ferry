/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import tech.smartboot.feat.cloud.CloudOptions;
import tech.smartboot.feat.cloud.FeatCloud;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpServer;
import tech.smartboot.ferry.core.config.ConfigException;

import java.util.function.Consumer;

/**
 * 启动入口。M1 只有一条主链路：<b>数据面转发 + 模型路由</b>。
 * <p>
 * 鉴权 / 配额 / 缓存 / 内容安全 / 审计 / 管理面全部留空，等主链路跑通再接。
 * 配置装载已下沉到数据面（{@code FerryConfigFactory} 的方法级 Bean，路径见 feat.yaml
 * 的 {@code ferry.config}），main 只负责进程级生命周期：起服务、退码语义（配置错误
 * exit 2）、优雅关停。装配分三块，别混在一起：
 * <ul>
 *   <li>{@code server.*}：路由与控制器（Feat Cloud 负责进程、路由、Bean）；</li>
 *   <li>{@code core.*}：配置快照与选路决策，纯内存、可裸测；</li>
 *   <li>{@code provider.*}：上游连接与转发。</li>
 * </ul>
 */
public final class Ferry {
    private static final Logger LOGGER = LoggerFactory.getLogger(Ferry.class);

    private final HttpServer server;

    private Ferry(HttpServer server) {
        this.server = server;
    }

    public static void main(String[] args) {
        try {
            start();
        } catch (Throwable t) {
            ConfigException configError = asConfigException(t);
            if (configError != null) {
                System.err.println("[ferry] 配置错误: " + configError.getMessage());
                System.exit(2);
            }
            System.err.println("[ferry] 启动失败: " + t.getMessage());
            t.printStackTrace();
            System.exit(1);
        }
    }

    /**
     * 供测试复用：同一份装配逻辑，测的就是线上跑的东西。监听地址由 feat.yaml 决定。
     */
    public static Ferry start() throws Exception {
        return start(-1);
    }

    /**
     * 测试需要避开 feat.yaml 里的常驻端口（8080），在这里注入。
     * 配置路径由系统属性 {@code ferry.config} 指向测试各自的临时文件
     * （见各测试 setUp——配置装载在容器里，测试用 sysprop 是唯一可变的运行期通道）。
     */
    static Ferry start(int port) throws Exception {
        HttpServer server = FeatCloud.cloudServer(new Consumer<CloudOptions>() {
            @Override
            public void accept(CloudOptions opt) {
                opt.setPackages("tech.smartboot.ferry");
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
        System.out.println("  listen   : http://" + server.options().getHost() + ":" + server.options().getPort() + "/");
        return new Ferry(server);
    }

    public void stop() {
        try {
            server.options().shutdownHook().run();
        } catch (Throwable t) {
            LOGGER.warn("停止失败: {}", t.getMessage());
        }
    }

    /**
     * 配置装载在容器里（FerryConfigFactory），{@code ConfigException} 会被 FeatCloud
     * 包进 {@code FeatException("application start exception")}——沿 cause 链找回来，
     * 保住"配置错误 -> exit 2 + 指路信息"的退码语义。
     */
    private static ConfigException asConfigException(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (c instanceof ConfigException) {
                return (ConfigException) c;
            }
        }
        return null;
    }
}

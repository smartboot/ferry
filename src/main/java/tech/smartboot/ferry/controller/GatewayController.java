/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.Router;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;


/**
 * 数据面与健康的 HTTP 入口（@Controller）。真正的数据面路由表在
 * {@link RouterTable}（@Bean）里——model-apis 的路由是配置驱动的，编译期不可知，
 * 所以入口用 {@code @RequestMapping("/*")} 全量接管，每个请求转发给 RouterTable 的
 * volatile 路由表（热更新整体替换）。
 * <p>
 * 健康端点与管理面端点路径固定，直接 {@code @RequestMapping} 注册为精确路由：
 * Feat Router 的精确路径分支先于 {@code /*} 通配分支检查。
 * <p>
 * Controller 实例不进 Bean 容器（无法被 @Autowired 注入），所以本类与
 * {@code AdminController} 之间没有相互引用，共同依赖 {@code RouterTable} 等 @Bean。
 */
@Controller
public class GatewayController {

    @Autowired
    private RouterTable routerTable;
    @Autowired
    private ProviderRegistry providerRegistry;

    /**
     * 进程存活检查：不依赖上游。GET-only，其他方法 405。
     */
    @RequestMapping("/healthz")
    public RouterHandler healthz() {
        return healthHandler(false);
    }

    /**
     * 就绪检查：配置中的 Provider 连接客户端已初始化；不主动探测供应商 API。
     */
    @RequestMapping("/readyz")
    public RouterHandler readyz() {
        return healthHandler(true);
    }

    /**
     * 数据面入口：注册阶段只执行一次，所有连接共享。每个请求都从 RouterTable 取
     * 当前路由表——热更新替换后，新请求立即走新表。
     */
    @RequestMapping("/*")
    public RouterHandler dataPlane() {
        return new RouterHandler() {

            @Override
            public void onHeaderComplete(HttpEndpoint request) throws IOException {
                router().onHeaderComplete(request);
            }

            @Override
            public void handle(Context ctx) throws Throwable {
                router().handle(ctx.Request);
            }

            @Override
            public void handle(Context ctx, CompletableFuture<Void> future) throws Throwable {
                router().handle(ctx.Request, future);
            }

            /**
             * 连接断开 = 调用方不要这个回答了，立刻取消上游。
             * 连接级的，不走路由表。
             */
            @Override
            public void onClose(HttpEndpoint request) {
                router().onClose(request);
            }
        };
    }

    private Router router() {
        return routerTable.router();
    }

    RouterHandler healthHandler(final boolean readiness) {
        return new RouterHandler() {
            @Override
            public void onHeaderComplete(HttpEndpoint request) throws IOException {
                if (!"GET".equalsIgnoreCase(request.getMethod())) {
                    Responder.error(request, 405, "method not allowed: " + request.getMethod(),
                            "invalid_request_error", "method_not_allowed");
                    return;
                }
                boolean ready = !readiness || providerRegistry.isReady();
                Responder.json(request, ready ? 200 : 503,
                        ready ? "{\"status\":\"ok\"}" : "{\"status\":\"not_ready\"}");
            }

            @Override
            public void handle(Context ctx) {
            }

            @Override
            public void handle(Context ctx, CompletableFuture<Void> future) {
                future.complete(null);
            }

            @Override
            public void onClose(HttpEndpoint request) {
            }
        };
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setRouterTable(RouterTable routerTable) {
        this.routerTable = routerTable;
    }

    public void setProviderRegistry(ProviderRegistry providerRegistry) {
        this.providerRegistry = providerRegistry;
    }
}

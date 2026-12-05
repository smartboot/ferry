/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.Router;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.core.config.ModelApiConfig;
import tech.smartboot.ferry.controller.forward.Forwarder;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;


@Controller
public class GatewayController {
    /**
     * openai 协议的默认路由（挂在 base-path 之后），与 {@link ModelApiHandler} 的端点分发一致。
     */
    private static final String[] OPENAI_ENDPOINTS = {"/v1/chat/completions", "/v1/completions", "/v1/embeddings", "/v1/models"};

    /**
     * 配置快照 Bean（{@code FerryConfig} 自带 {@code @Bean("config")}，不可变）。
     */
    @Autowired
    private FerryConfig config;

    /**
     * 转发引擎。跨路由表存活：连接断开等在途状态不属于任何一代路由表。
     */
    @Autowired
    private Forwarder forwarder;

    @Autowired
    private ProviderRegistry providerRegistry;
    /**
     * 内部路由表：base-path + 端点 -> 该模型 API 的 {@link ModelApiHandler}，尾挂一条 {@code /*}
     * 兜底。{@code volatile}：路由变更时重新 build 一个 Router 替换，在途请求持旧引用收尾。
     */
    private volatile Router router;


    /**
     * 组装数据面并注册路由。字段注入完成之后才会执行，所以这里能安全使用 {@code config}。
     */
    @PostConstruct
    public void init() {
        this.router = buildRouter();
    }

    private Router buildRouter() {
        Router router = new Router();
        router.route("/healthz", healthHandler(false));
        router.route("/readyz", healthHandler(true));
        for (ModelApiConfig api : config.modelApis()) {
            ModelApiHandler handler = new ModelApiHandler(forwarder, api);
            String prefix = api.basePath();
            for (String endpoint : OPENAI_ENDPOINTS) {
                router.route(prefix + endpoint, handler);
            }
        }
        router.route("/*", notFoundHandler());
        return router;
    }

    private static RouterHandler notFoundHandler() {
        return new RouterHandler() {
            @Override
            public void onHeaderComplete(HttpEndpoint request) throws IOException {
                Responder.error(request, 404, "unknown path: " + request.getRequestURI(),
                        "invalid_request_error", "not_found");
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

    /**
     * 数据面入口：返回注入的 RouterHandler 单例。注册阶段只执行一次，所有连接共享。
     */
    @RequestMapping("/*")
    public RouterHandler dataPlane() {
        return new RouterHandler() {


            @Override
            public void onHeaderComplete(HttpEndpoint request) throws IOException {
                router.onHeaderComplete(request);
            }

            @Override
            public void handle(Context ctx) throws Throwable {
                router.handle(ctx.Request);
            }

            @Override
            public void handle(Context ctx, CompletableFuture<Void> future) throws Throwable {
                router.handle(ctx.Request, future);
            }

            /**
             * 连接断开 = 调用方不要这个回答了，立刻取消上游。
             * 连接级的，不走路由表。
             */
            @Override
            public void onClose(HttpEndpoint request) {
                router.onClose(request);
            }


        };
    }


    public void setConfig(FerryConfig config) {
        this.config = config;
    }

    public void setForwarder(Forwarder forwarder) {
        this.forwarder = forwarder;
    }

    public void setProviderRegistry(ProviderRegistry providerRegistry) {
        this.providerRegistry = providerRegistry;
    }
}

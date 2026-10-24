/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.server;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.Router;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.core.config.ModelApiConfig;
import tech.smartboot.ferry.server.proxy.ChatProxy;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

/**
 * 数据面入口：{@code /*} 命中的都是它，本身是内部 {@link Router} 的代理包装。
 * <p>
 * 每个回调转交给 Router，由它内部 match 并分发到命中模型 API 的子路由
 * （{@link ApiRoute}：模型 API 内的路由逻辑；{@code ChatProxy}：纯转发引擎）。
 * 路由发生变更时重新 build 一个 Router 替换 {@link #router} 即可（M2 热加载的入口），
 * 在途请求持着旧子路由的引用自然收尾。
 * <p>
 * 之所以是一个 {@link RouterHandler} 而不是控制器里的普通方法：只有让这个实例成为
 * {@code serverHandler}，框架才会在连接断开时回调 {@link #onClose}——
 * 那是"客户端放弃 → 取消上游 → 停止计费"的唯一触发点（见 ADR-0002）。
 * <p>
 * 生命周期（feat-cloud-aot 编译期生成、按阶段执行）：容器实例化 ->
 * {@code @Autowired} 注入配置快照 Bean（{@link FerryConfig} 自身即 {@code @Bean("config")}
 * 的实例，此时是尚未装载的引用） -> {@code @PostConstruct} 阶段按 order 依次执行：
 * FerryConfig（order=0）先装载快照，本类（默认 order）再 buildRouter ->
 * {@code router} 注册为路由处理器。
 * <p>
 * 配置快照只在 {@code @PostConstruct} 读一次，请求期读的是派生对象图（各
 * {@link ApiRoute} 持有的模型 API 配置）。因此 M2 热加载不走"换引用"，而是
 * 拿新快照重新 build Router（替换 {@link #router}）并重建 ChatProxy 的连接池。
 */
@Bean
public final class ModelRouterHandler implements RouterHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(ModelRouterHandler.class);

    /**
     * openai 协议的默认路由（挂在 base-path 之后），与 {@link ApiRoute} 的端点分发一致。
     */
    private static final String[] OPENAI_ENDPOINTS = {
            "/v1/chat/completions", "/v1/completions", "/v1/embeddings", "/v1/models"
    };

    /**
     * 配置快照 Bean（{@code FerryConfig} 自带 {@code @Bean("config")}，不可变，见 ADR-0001）。
     */
    @Autowired
    private FerryConfig config;

    /**
     * 转发引擎。跨路由表存活：连接断开等在途状态不属于任何一代路由表。
     */
    @Autowired
    private ChatProxy proxy;
    /**
     * 内部路由表：base-path + 端点 -> 该模型 API 的 {@link ApiRoute}，尾挂一条 {@code /*}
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
        for (ModelApiConfig api : config.modelApis()) {
            ApiRoute route = new ApiRoute(proxy, api);
            String prefix = api.basePath();
            for (String endpoint : OPENAI_ENDPOINTS) {
                router.route(prefix + endpoint, route);
            }
        }
        // 兜底：没被任何模型 API 接住的路径，回 OpenAI 风格 404（替代框架默认 404 页）
        router.route("/*", UnknownRoute.INSTANCE);
        return router;
    }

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

    /**
     * 内部路由表的兜底：打错的 URL 在这里显式收口成 OpenAI 风格 404，
     * 不该被当成 JSON 解析失败回 400。
     */
    private static final class UnknownRoute implements RouterHandler {
        static final UnknownRoute INSTANCE = new UnknownRoute();

        @Override
        public void handle(Context ctx) throws Throwable {
            handle(ctx, new CompletableFuture<Void>());
        }

        @Override
        public void handle(Context ctx, CompletableFuture<Void> future) throws Throwable {
            HttpRequest request = ctx.Request;
            Responder.error(request, 404, "unknown endpoint: " + request.getRequestURI(),
                    "invalid_request_error", "unknown_endpoint");
            future.complete(null);
        }
    }

    public void setConfig(FerryConfig config) {
        this.config = config;
    }

    public void setProxy(ChatProxy proxy) {
        this.proxy = proxy;
    }
}

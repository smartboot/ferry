/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.dataplane;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.core.server.handler.HttpStaticResourceHandler;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.Router;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.forward.Forwarder;
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.protocol.Protocol;
import tech.smartboot.ferry.protocol.Responder;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 数据面路由表：model-apis 的 base-path + 协议端点 -> {@link ModelApiHandler}，尾挂 {@code /*}
 * 兜底 404。
 * <p>
 * 做成独立 {@code @Bean}（而不是 DataPlaneController 的内部状态）的原因：配置换代
 * 时 {@link ConfigRefresher} 需要重建它，而 Feat Cloud 的 Controller 实例不进
 * Bean 容器（无法被 @Autowired 注入）——Controller 与 Bean 之间不能互相引用，
 * 只能共同依赖本 Bean。
 * <p>
 * {@code router} 是 volatile：换代时重新 build 一个 Router 整体替换，在途请求持旧
 * 引用收尾。装配顺序契约：order=120 在 config(0)/forwarder(50)/registry(100) 之后，
 * postConstruct 里读到的配置必然已装载；框架的 router 注册阶段先于 postConstruct，
 * 数据面入口（{@code DataPlaneController.dataPlane()}）每次回调读 {@link #router()}，
 * 那时本表必然已初始化。
 */
@Bean(value = "routerTable", order = 120)
public final class RouterTable {
    /**
     * openai 协议的默认路由（挂在 base-path 之后），与 {@link ModelApiHandler} 的端点分发一致。
     */
    private static final String[] OPENAI_ENDPOINTS = {"/v1/chat/completions", "/v1/completions", "/v1/embeddings", "/v1/models"};
    /**
     * anthropic 协议的默认路由。
     */
    private static final String[] ANTHROPIC_ENDPOINTS = {"/v1/messages", "/v1/models"};

    @Autowired
    private FerryConfig config;
    @Autowired
    private Forwarder forwarder;
    /**
     * DB 模式注入（消费者鉴权逐请求查库）；YAML 模式为 null，handler 回退快照比对。
     */
    @Autowired
    private tech.smartboot.ferry.persistence.mapper.ApiKeyMapper apiKeyMapper;
    /**
     * DB 模式注入（授权关系权限校验）；YAML 模式为 null。
     */
    @Autowired
    private tech.smartboot.ferry.persistence.mapper.ApiKeyGrantMapper apiKeyGrantMapper;

    private final AtomicReference<Router> router = new AtomicReference<Router>();

    @PostConstruct
    public void init() {
        router.set(build());
    }

    /**
     * 当前生效的路由表。数据面入口每次请求读取（volatile 语义），热更新替换后立即对新请求生效。
     */
    public Router router() {
        Router current = router.get();
        if (current == null) {
            // 理论不可达：框架 router 阶段早于 postConstruct，但入口回调必然晚于 postConstruct。
            // 守卫在这里是为了把"装配顺序被破坏"暴露成显式错误而不是 NPE。
            throw new IllegalStateException("路由表尚未初始化（Bean 装配顺序被破坏）");
        }
        return current;
    }

    /**
     * 配置换代：整体替换配置快照并重建路由表。调用方（{@link ConfigRefresher}，含
     * 30s 轮询与 CRUD 即时触发）负责先完成 ProviderRegistry 的连接池替换——
     * 路由表指向的服务必须先就位。
     */
    public void applyConfig(FerryConfig fresh) {
        this.config = fresh;
        router.set(build());
    }

    private Router build() {
        Router table = new Router();
        for (ModelApiConfig api : config.modelApis()) {
            ModelApiHandler handler = new ModelApiHandler(forwarder, api, apiKeyMapper, apiKeyGrantMapper);
            String prefix = api.basePath();
            String[] endpoints = Protocol.isAnthropic(api.protocol())
                    ? ANTHROPIC_ENDPOINTS : OPENAI_ENDPOINTS;
            for (String endpoint : endpoints) {
                table.route(prefix + endpoint, handler);
            }
        }
        table.route("/*", notFoundHandler());
        return table;
    }

    /**
     * 兜底 404——但在回 404 之前先看 {@code classpath:static} 里有没有对应资源：
     * 前端管理台的构建产物打进 JAR 后由这里服务（单 JAR 交付形态）。
     * <p>
     * 数据面路由（base-path + 协议端点）永远优先于静态资源——管理台资源名
     * 与 {@code /v1/*} 形态天然不重叠，但入口配置是用户数据，不能反过来让静态资源
     * 抢占数据面路径。用 Feat Core 的 {@link HttpStaticResourceHandler}（classpath 分支）：
     * 内容类型、gzip 协商、路径穿越防护都是它的职责，这里只做存在性探测与委托。
     * 资源不存在（含打包时未带前端的发布形态）则保持原 404 行为不变。
     */
    private static RouterHandler notFoundHandler() {
        return new RouterHandler() {
            private final HttpStaticResourceHandler staticHandler = new HttpStaticResourceHandler(
                    opt -> opt.baseDir("classpath:static"));

            @Override
            public void onHeaderComplete(HttpEndpoint request) throws IOException {
                if (serveStatic(request)) {
                    return;
                }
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

            /**
             * 命中静态资源时开始响应并返回 true。只接受 GET/HEAD（静态语义）。
             * 探测与 {@link HttpStaticResourceHandler#handleClassPath} 同一口径：
             * 它的 classPath 是 "static"（无斜杠），拼接收<b>带前导斜杠的 URI</b>；
             * "/" 回落 index.html、无扩展名回落 .html。
             */
            private boolean serveStatic(HttpEndpoint request) {
                String method = request.getMethod();
                if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                    return false;
                }
                String uri = request.getRequestURI();
                if (uri.indexOf("..") >= 0) {
                    // 穿越形态直接按数据面 404 处理（handleClassPath 也会拦，这里省一次委托）
                    return false;
                }
                if (uri.isEmpty() || "/".equals(uri)) {
                    // 根路径映射到入口页；不能把 "/" 原样交给 handleClassPath——
                    // jar 里 "static/" 目录本身是个可命中资源，会以 0 字节 octet-stream 落盘
                    uri = "/index.html";
                }
                ClassLoader loader = HttpStaticResourceHandler.class.getClassLoader();
                if (loader.getResource("static" + uri) == null) {
                    String fallback = uri.lastIndexOf('.') <= uri.lastIndexOf('/')
                            ? "static" + uri + ".html" : null;
                    if (fallback == null || loader.getResource(fallback) == null) {
                        return false;
                    }
                }
                // index.html 必须每次回源校验（hash 化的 assets 可以永久缓存）
                if (uri.endsWith("index.html")) {
                    request.getResponse().setHeader("Cache-Control", "no-cache, must-revalidate");
                }
                try {
                    staticHandler.handleClassPath(request, new CompletableFuture<Void>(), uri);
                    return true;
                } catch (Throwable error) {
                    // 静态服务失败回退 404：管理台是旁路，不拖垮数据面错误语义
                    return false;
                }
            }
        };
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setConfig(FerryConfig config) {
        this.config = config;
    }

    public void setForwarder(Forwarder forwarder) {
        this.forwarder = forwarder;
    }

    public void setApiKeyMapper(tech.smartboot.ferry.persistence.mapper.ApiKeyMapper apiKeyMapper) {
        this.apiKeyMapper = apiKeyMapper;
    }

    public void setApiKeyGrantMapper(tech.smartboot.ferry.persistence.mapper.ApiKeyGrantMapper apiKeyGrantMapper) {
        this.apiKeyGrantMapper = apiKeyGrantMapper;
    }
}

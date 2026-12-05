/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.admin;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.controller.Responder;
import tech.smartboot.ferry.controller.RouterTable;
import tech.smartboot.ferry.core.config.AdminConfig;
import tech.smartboot.ferry.core.config.ConfigException;
import tech.smartboot.ferry.core.config.ConfigLoader;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.core.config.ModelApiConfig;
import tech.smartboot.ferry.core.config.ModelConfig;
import tech.smartboot.ferry.core.config.RouteStrategy;
import tech.smartboot.ferry.core.config.ServiceConfig;
import tech.smartboot.ferry.metrics.UsageMetrics;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.io.IOException;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.concurrent.CompletableFuture;

/**
 * 管理面端点：用量、指标、状态、配置视图、热更新、控制台。只读旁路——不参与数据面转发。
 * <p>
 * 路由用 {@code @Controller("admin")} + {@code @RequestMapping} 注册为精确路由
 * （Feat Router 精确分支优先于数据面 {@code /*} 通配）；每个方法返回 {@link RouterHandler}，
 * 保留头阶段（onHeaderComplete）的完整控制——鉴权、状态码与 Content-Type 都在这里裁决。
 * <p>
 * fail-closed：{@code admin.api-keys} 未配置时管理面整体关闭（所有 /admin 路径按 404
 * 处理，不暴露"有没有管理面"这个信息本身）。
 * <p>
 * 配置快照从 {@link ProviderRegistry#config()} 读——热更新换代后视图与鉴权立即跟随新
 * 配置，无需本类持有可变引用。Controller 实例不进 Bean 容器，本类与 GatewayController
 * 互不引用，共同依赖 {@code RouterTable} 等 @Bean。
 */
@Controller("admin")
public final class AdminController {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdminController.class);
    private static final Charset UTF8 = Charset.forName("UTF-8");

    @Autowired
    private UsageMetrics usageMetrics;
    @Autowired
    private ProviderRegistry providerRegistry;
    @Autowired
    private RouterTable routerTable;

    /**
     * {@code GET /admin/usage}：用量与延迟的 JSON 视图。
     */
    @RequestMapping("/usage")
    public RouterHandler usage() {
        return new AdminHandler("GET") {
            @Override
            protected String body() {
                return usageMetrics.usageJson();
            }
        };
    }

    /**
     * {@code GET /admin/metrics}：Prometheus 文本视图。
     */
    @RequestMapping("/metrics")
    public RouterHandler metrics() {
        return new AdminHandler("GET") {
            @Override
            protected String body() {
                return usageMetrics.prometheus();
            }

            @Override
            protected String contentType() {
                return "text/plain; version=0.0.4; charset=utf-8";
            }
        };
    }

    /**
     * {@code GET /admin/status}：运行状态快照。
     */
    @RequestMapping("/status")
    public RouterHandler status() {
        return new AdminHandler("GET") {
            @Override
            protected String body() {
                FerryConfig config = config();
                JSONObject json = new JSONObject();
                json.put("ready", providerRegistry.isReady());
                json.put("inFlight", usageMetrics.totalInflight());
                json.put("uptimeSeconds", (System.currentTimeMillis() - usageMetrics.startedAtMillis()) / 1000);
                json.put("services", config.services().size());
                json.put("modelApis", config.modelApis().size());
                json.put("adminEnabled", config.admin().enabled());
                return json.toJSONString();
            }
        };
    }

    /**
     * {@code GET /admin/config}：当前生效配置（密钥一律掩码）。
     */
    @RequestMapping("/config")
    public RouterHandler configView() {
        return new AdminHandler("GET") {
            @Override
            protected String body() {
                return configJson(config());
            }
        };
    }

    /**
     * {@code POST /admin/reload}：重新加载并校验 ferry.yaml，成功则原子替换运行快照
     * （连接池换代退役 + 路由表重建；在途请求持旧引用收尾）。失败返回 400 与原因，
     * 运行时保持原状。路径解析与启动一致（sysprop / env / feat.yaml 兜底）。
     */
    @RequestMapping("/reload")
    public RouterHandler reload() {
        return new RouterHandler() {
            @Override
            public void onHeaderComplete(HttpEndpoint request) throws IOException {
                if (!"POST".equalsIgnoreCase(request.getMethod())) {
                    Responder.error(request, 405, "method not allowed: " + request.getMethod(),
                            "invalid_request_error", "method_not_allowed");
                    return;
                }
                if (!authorized(request)) {
                    Responder.error(request, 404, "unknown path: " + request.getRequestURI(),
                            "invalid_request_error", "not_found");
                    return;
                }
                respond(request, reloadNow());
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
     * {@code GET /admin/console}：单页控制台（静态资源，无外部依赖）。
     * 页面本身不带密钥；数据请求由页面内输入的 admin key 鉴权。
     */
    @RequestMapping("/console")
    public RouterHandler console() {
        return new RouterHandler() {
            @Override
            public void onHeaderComplete(HttpEndpoint request) throws IOException {
                if (!"GET".equalsIgnoreCase(request.getMethod())) {
                    Responder.error(request, 405, "method not allowed: " + request.getMethod(),
                            "invalid_request_error", "method_not_allowed");
                    return;
                }
                byte[] body = consoleHtml();
                tech.smartboot.feat.core.server.HttpResponse response = request.getResponse();
                response.setHttpStatus(200, "OK");
                response.setHeader("Content-Type", "text/html;charset=utf-8");
                response.setContentLength(body.length);
                response.write(body);
                response.close();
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

    // ------------------------------------------------------------------ 热更新编排

    /**
     * reload 的编排顺序是契约：<b>先换连接池，再换路由表</b>——新路由表引用的服务必须先就位。
     * 配置装载/校验失败在第一步就抛出，不会碰任何运行时状态。
     */
    private synchronized ReloadOutcome reloadNow() {
        final FerryConfig fresh;
        try {
            fresh = ConfigLoader.loadFile(java.nio.file.Paths.get(config().resolvedConfigPath()));
        } catch (ConfigException e) {
            return ReloadOutcome.failed("配置校验失败，运行时未变更: " + e.getMessage());
        }
        try {
            providerRegistry.reload(fresh);
            routerTable.applyConfig(fresh);
        } catch (RuntimeException e) {
            LOGGER.warn("reload failed: " + e);
            return ReloadOutcome.failed("运行时替换失败: " + e.getMessage());
        }
        return ReloadOutcome.succeeded(fresh);
    }

    private static void respond(HttpEndpoint request, ReloadOutcome outcome) {
        if (outcome.success) {
            JSONObject json = new JSONObject();
            json.put("success", true);
            json.put("message", outcome.message);
            Responder.json(request, 200, json.toJSONString());
        } else {
            JSONObject json = new JSONObject();
            json.put("success", false);
            json.put("error", outcome.message);
            Responder.json(request, 400, json.toJSONString());
        }
    }

    /** reload 结果。 */
    private static final class ReloadOutcome {
        final boolean success;
        final String message;

        private ReloadOutcome(boolean success, String message) {
            this.success = success;
            this.message = message;
        }

        static ReloadOutcome succeeded(FerryConfig fresh) {
            return new ReloadOutcome(true, "已生效: services=" + fresh.services().size()
                    + ", modelApis=" + fresh.modelApis().size()
                    + (fresh.admin().enabled() ? ", admin=on" : ", admin=off"));
        }

        static ReloadOutcome failed(String message) {
            return new ReloadOutcome(false, message);
        }
    }

    // ------------------------------------------------------------------ 实现

    /**
     * 管理端点的公共骨架：方法校验 + admin key 鉴权 + JSON/文本输出。
     * 鉴权失败不区分"key 错"与"没配 key"——对外都是 404，管理面存在性不外泄。
     */
    private abstract class AdminHandler implements RouterHandler {
        private final String method;

        AdminHandler(String method) {
            this.method = method;
        }

        @Override
        public void onHeaderComplete(HttpEndpoint request) throws IOException {
            if (!method.equalsIgnoreCase(request.getMethod())) {
                Responder.error(request, 405, "method not allowed: " + request.getMethod(),
                        "invalid_request_error", "method_not_allowed");
                return;
            }
            if (!authorized(request)) {
                Responder.error(request, 404, "unknown path: " + request.getRequestURI(),
                        "invalid_request_error", "not_found");
                return;
            }
            byte[] body = body().getBytes(UTF8);
            tech.smartboot.feat.core.server.HttpResponse response = request.getResponse();
            response.setHttpStatus(200, "OK");
            response.setHeader("Content-Type", contentType());
            response.setContentLength(body.length);
            response.write(body);
            response.close();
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

        protected String contentType() {
            return "application/json;charset=utf-8";
        }

        protected abstract String body();
    }

    /**
     * admin key 校验：常量时间比较（与管理面密钥数同量级的比较，无计时泄露）。
     * 管理面未启用直接 false。
     */
    private boolean authorized(HttpRequest request) {
        AdminConfig admin = config().admin();
        if (!admin.enabled()) {
            return false;
        }
        String token = bearer(request.getHeader("Authorization"));
        byte[] supplied = token.getBytes(UTF8);
        for (String key : admin.apiKeys()) {
            if (MessageDigest.isEqual(key.getBytes(UTF8), supplied)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 当前生效配置快照：从 Registry 读（reload 换代后立即新鲜）。
     */
    private FerryConfig config() {
        return providerRegistry.config();
    }

    private static String bearer(String authorization) {
        if (authorization == null) {
            return "";
        }
        String v = authorization.trim();
        if (v.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return v.substring(7).trim();
        }
        return v;
    }

    /**
     * 配置视图：结构与 ferry.yaml 对齐，密钥只露前 4 位 + 掩码。
     */
    private static String configJson(FerryConfig config) {
        JSONObject root = new JSONObject();
        JSONArray services = new JSONArray();
        for (ServiceConfig service : config.services().values()) {
            JSONObject json = new JSONObject();
            json.put("name", service.name());
            json.put("protocol", service.protocol());
            json.put("baseUrl", service.baseUrl());
            json.put("apiKey", mask(service.apiKey()));
            json.put("timeoutMs", service.timeoutMs());
            json.put("maxConcurrency", service.maxConcurrency());
            services.add(json);
        }
        root.put("services", services);

        JSONArray apis = new JSONArray();
        for (ModelApiConfig api : config.modelApis()) {
            JSONObject apiJson = new JSONObject();
            apiJson.put("name", api.name());
            apiJson.put("protocol", api.protocol());
            apiJson.put("basePath", api.basePath().isEmpty() ? "/" : api.basePath());
            apiJson.put("authEnabled", api.authEnabled());
            JSONArray models = new JSONArray();
            for (ModelConfig model : api.models()) {
                JSONObject modelJson = new JSONObject();
                modelJson.put("name", model.name());
                JSONArray variants = new JSONArray();
                for (RouteStrategy variant : model.variants()) {
                    JSONObject variantJson = new JSONObject();
                    variantJson.put("service", variant.provider());
                    variantJson.put("model", variant.upstreamModel());
                    variantJson.put("weight", variant.weight());
                    variants.add(variantJson);
                }
                modelJson.put("providers", variants);
                models.add(modelJson);
            }
            apiJson.put("models", models);
            apis.add(apiJson);
        }
        root.put("modelApis", apis);
        return root.toJSONString();
    }

    private static String mask(String key) {
        if (key == null || key.isEmpty()) {
            return "";
        }
        return key.length() <= 4 ? "****" : key.substring(0, 4) + "****";
    }

    // ------------------------------------------------------------------ 控制台静态页

    /**
     * 控制台静态页（classpath: console.html）。首请求时装载并缓存；资源缺失则返回占位文本——
     * 管理面其余端点照常可用（CLI 运维不受影响）。
     */
    private static byte[] consoleHtml() {
        byte[] cached = CONSOLE_CACHE;
        if (cached != null) {
            return cached;
        }
        try {
            java.io.InputStream in = AdminController.class.getResourceAsStream("/console.html");
            if (in == null) {
                return "console unavailable".getBytes(UTF8);
            }
            try {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
                cached = out.toByteArray();
            } finally {
                in.close();
            }
            CONSOLE_CACHE = cached;
            return cached;
        } catch (IOException e) {
            return "console unavailable".getBytes(UTF8);
        }
    }

    private static volatile byte[] CONSOLE_CACHE;

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setUsageMetrics(UsageMetrics usageMetrics) {
        this.usageMetrics = usageMetrics;
    }

    public void setProviderRegistry(ProviderRegistry providerRegistry) {
        this.providerRegistry = providerRegistry;
    }

    public void setRouterTable(RouterTable routerTable) {
        this.routerTable = routerTable;
    }
}

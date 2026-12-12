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
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.cloud.annotation.Param;
import tech.smartboot.feat.cloud.annotation.interceptor.Interceptors;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.controller.RouterTable;
import tech.smartboot.ferry.config.ConfigException;
import tech.smartboot.ferry.config.ConfigLoader;
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.config.ServiceConfig;
import tech.smartboot.ferry.config.ModelConfig;
import tech.smartboot.ferry.config.RouteStrategy;
import tech.smartboot.ferry.config.ServiceConfig;
import tech.smartboot.ferry.metrics.UsageMetrics;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;

/**
 * 管理面端点：用量、指标、状态、配置视图、热更新、控制台。只读旁路——不参与数据面转发。
 * <p>
 * 纯 200+值的端点（usage/status/config/metrics/reload）直接用 {@code @RequestMapping}
 * 方法返回值表达——值由 Feat Cloud 序列化写出；非 200 语义（鉴权失败、reload 校验失败）
 * 通过 {@link HttpException} 表达（框架渲染为带状态码的错误响应）。
 * 鉴权统一在类级拦截器 {@link AdminAuthInterceptor}（自注入 Registry、404 fail-closed，
 * 不暴露管理面存在性）——本类不持有任何鉴权逻辑。
 * 唯一的 {@link RouterHandler} 形态是 console：静态 HTML 原始字节 + text/html 头，
 * 是真正的头阶段控制场景；它在启动期被调用一次注册，鉴权由自身裁决（公开静态页）。
 * <p>
 * 配置快照从 {@link ProviderRegistry#config()} 读——热更新换代后视图立即跟随新
 * 配置。Controller 实例不进 Bean 容器，本类与 GatewayController 互不引用，共同依赖
 * {@code RouterTable} 等 @Bean。类不可声明 final（AOT 为拦截器生成子类）。
 */
@Controller("admin")
@Interceptors(AdminAuthInterceptor.class)
public class AdminController implements AdminSecured {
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
    @RequestMapping(value = "/usage", method = RequestMethod.GET)
    public JSONObject usage() {
        return usageMetrics.usageData();
    }

    /**
     * {@code GET /admin/logs?limit=50}：最近请求明细（进程内 ring buffer，重启即失）。
     * limit 缺省 50、上限 200（缓冲容量）。
     */
    @RequestMapping(value = "/logs", method = RequestMethod.GET)
    public JSONObject logs(@Param("limit") Integer limit) {
        int effective = limit == null ? 50 : Math.max(1, Math.min(200, limit));
        return usageMetrics.recentRequests(effective);
    }

    /**
     * {@code GET /admin/metrics}：Prometheus 文本视图（String 返回 → text/plain）。
     */
    @RequestMapping(value = "/metrics", method = RequestMethod.GET)
    public String metrics() {
        return usageMetrics.prometheus();
    }

    /**
     * {@code GET /admin/status}：运行状态快照。
     */
    @RequestMapping(value = "/status", method = RequestMethod.GET)
    public JSONObject status() {
        FerryConfig config = config();
        JSONObject json = new JSONObject();
        json.put("ready", providerRegistry.isReady());
        json.put("inFlight", usageMetrics.totalInflight());
        json.put("uptimeSeconds", (System.currentTimeMillis() - usageMetrics.startedAtMillis()) / 1000);
        json.put("services", config.services().size());
        json.put("modelApis", config.modelApis().size());
        json.put("adminEnabled", config.admin().enabled());
        return json;
    }

    /**
     * {@code GET /admin/config}：当前生效配置（密钥一律掩码）。
     */
    @RequestMapping(value = "/config", method = RequestMethod.GET)
    public JSONObject configView() {
        return configJson(config());
    }

    /**
     * {@code POST /admin/reload}：重新加载并校验 ferry.yaml，成功则原子替换运行快照
     * （连接池换代退役 + 路由表重建；在途请求持旧引用收尾）。失败抛 400（框架错误响应），
     * 运行时保持原状。路径解析与启动一致（sysprop / env / feat.yaml 兜底）。
     * 响应带变更摘要（services / model-apis 的增删改口径，密钥只报"已更换"不回显值）。
     */
    @RequestMapping(value = "/reload", method = RequestMethod.POST)
    public JSONObject reload() {
        final FerryConfig fresh;
        try {
            fresh = ConfigLoader.loadFile(java.nio.file.Paths.get(config().resolvedConfigPath()));
        } catch (ConfigException e) {
            throw new HttpException(HttpStatus.BAD_REQUEST,
                    "配置校验失败，运行时未变更: " + e.getMessage());
        }
        JSONObject changes = configDiff(config(), fresh);
        swapRuntime(fresh);
        JSONObject json = new JSONObject();
        json.put("success", true);
        json.put("message", "已生效: services=" + fresh.services().size()
                + ", modelApis=" + fresh.modelApis().size()
                + (fresh.admin().enabled() ? ", admin=on" : ", admin=off"));
        json.put("changes", changes);
        return json;
    }

    /**
     * 运行时换代。synchronized：并发 reload 必须串行，否则"换连接池"与"换路由表"
     * 两个动作可能交错成"路由表 A + 连接池 B"的分裂态。注意不能把 synchronized 放在
     * reload() 方法本身——AOT 为拦截器生成的子类覆盖方法，锁会失效。
     */
    private synchronized void swapRuntime(FerryConfig fresh) {
        // 编排顺序是契约：先换连接池，再换路由表——新路由表引用的服务必须先就位
        try {
            providerRegistry.reload(fresh);
            routerTable.applyConfig(fresh);
        } catch (RuntimeException e) {
            LOGGER.warn("reload failed: " + e);
            throw new HttpException(HttpStatus.BAD_REQUEST, "运行时替换失败: " + e.getMessage());
        }
    }

    /**
     * {@code GET /admin/console}：单页控制台（静态资源，无外部依赖）。
     * 页面本身不带密钥；数据请求由页面内输入的 admin key 鉴权。
     */
    @RequestMapping(value = "/console", method = RequestMethod.GET)
    public RouterHandler console() {
        return new RouterHandler() {
            @Override
            public void onHeaderComplete(HttpEndpoint request) throws IOException {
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

    // ------------------------------------------------------------------ 鉴权（拦截器入口）

    /**
     * 当前生效配置快照：从 Registry 读（reload 换代后立即新鲜）。
     */
    private FerryConfig config() {
        return providerRegistry.config();
    }

    /**
     * 配置视图：结构与 ferry.yaml 对齐，密钥只露前 4 位 + 掩码。
     */
    private static JSONObject configJson(FerryConfig config) {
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
        return root;
    }

    /**
     * 新旧快照的变更摘要（reload 响应用）：services / model-apis 的增删改口径。
     * 值级变化只报字段名不报值（密钥类尤其不回显）；model-apis 的模型集合变化
     * 报模型名增删，路由变体（weight/上游模型）不逐条展开——要看值去 /admin/config。
     */
    private static JSONObject configDiff(FerryConfig oldConfig, FerryConfig fresh) {
        JSONObject root = new JSONObject();

        // services：按名称对齐
        JSONObject services = new JSONObject();
        List<String> svcAdded = new ArrayList<String>();
        List<String> svcRemoved = new ArrayList<String>();
        List<String> svcChanged = new ArrayList<String>();
        for (String name : fresh.services().keySet()) {
            ServiceConfig svc = fresh.services().get(name);
            ServiceConfig prev = oldConfig.services().get(name);
            if (prev == null) {
                svcAdded.add(name);
            } else {
                List<String> fields = new ArrayList<String>();
                if (!prev.protocol().equals(svc.protocol())) fields.add("protocol");
                if (!prev.baseUrl().equals(svc.baseUrl())) fields.add("baseUrl");
                if (!Objects.equals(prev.apiKey(), svc.apiKey())) fields.add("apiKey");
                if (prev.timeoutMs() != svc.timeoutMs()) fields.add("timeout");
                if (prev.maxConcurrency() != svc.maxConcurrency()) fields.add("maxConcurrency");
                if (!fields.isEmpty()) {
                    svcChanged.add(name + ": " + String.join(", ", fields));
                }
            }
        }
        for (String name : oldConfig.services().keySet()) {
            if (!fresh.services().containsKey(name)) {
                svcRemoved.add(name);
            }
        }
        services.put("added", svcAdded);
        services.put("removed", svcRemoved);
        services.put("changed", svcChanged);
        root.put("services", services);

        // model-apis：按名称对齐
        JSONObject apis = new JSONObject();
        List<String> apiAdded = new ArrayList<String>();
        List<String> apiRemoved = new ArrayList<String>();
        List<String> apiChanged = new ArrayList<String>();
        Map<String, ModelApiConfig> freshApis = new LinkedHashMap<String, ModelApiConfig>();
        for (ModelApiConfig api : fresh.modelApis()) {
            freshApis.put(api.name(), api);
        }
        Map<String, ModelApiConfig> oldApis = new LinkedHashMap<String, ModelApiConfig>();
        for (ModelApiConfig api : oldConfig.modelApis()) {
            oldApis.put(api.name(), api);
        }
        for (Map.Entry<String, ModelApiConfig> entry : freshApis.entrySet()) {
            ModelApiConfig api = entry.getValue();
            ModelApiConfig prev = oldApis.get(entry.getKey());
            if (prev == null) {
                apiAdded.add(entry.getKey());
                continue;
            }
            List<String> fields = new ArrayList<String>();
            if (!prev.protocol().equals(api.protocol())) fields.add("protocol");
            if (!prev.basePath().equals(api.basePath())) fields.add("basePath");
            if (prev.authEnabled() != api.authEnabled()) fields.add("authEnabled");
            // 模型集合增删（公开模型名的增删；变体权重不展开）
            Set<String> freshModels = api.exposedModels();
            Set<String> oldModels = prev.exposedModels();
            List<String> modelsAdded = new ArrayList<String>(freshModels);
            modelsAdded.removeAll(oldModels);
            List<String> modelsRemoved = new ArrayList<String>(oldModels);
            modelsRemoved.removeAll(freshModels);
            if (!modelsAdded.isEmpty()) fields.add("+models: " + String.join(", ", modelsAdded));
            if (!modelsRemoved.isEmpty()) fields.add("-models: " + String.join(", ", modelsRemoved));
            if (!fields.isEmpty()) {
                apiChanged.add(entry.getKey() + ": " + String.join(", ", fields));
            }
        }
        for (String name : oldApis.keySet()) {
            if (!freshApis.containsKey(name)) {
                apiRemoved.add(name);
            }
        }
        apis.put("added", apiAdded);
        apis.put("removed", apiRemoved);
        apis.put("changed", apiChanged);
        root.put("modelApis", apis);

        // 无任何变化时给一个显式标记，前端可以区分"重载成功且无变化"
        boolean any = !svcAdded.isEmpty() || !svcRemoved.isEmpty() || !svcChanged.isEmpty()
                || !apiAdded.isEmpty() || !apiRemoved.isEmpty() || !apiChanged.isEmpty();
        root.put("changed", any);
        return root;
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

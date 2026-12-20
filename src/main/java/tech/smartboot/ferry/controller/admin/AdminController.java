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
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.config.UpstreamConfig;
import tech.smartboot.ferry.config.ModelConfig;
import tech.smartboot.ferry.config.RouteStrategy;
import tech.smartboot.ferry.metrics.UsageMetrics;
import tech.smartboot.ferry.controller.dataplane.ConfigCenter;
import tech.smartboot.ferry.upstream.UpstreamClientManager;

import java.util.List;

/**
 * 管理面端点：用量、状态、配置视图。只读旁路——不参与数据面转发，也不持有任何
 * 变更通道（配置换代由数据面的 {@code ConfigCenter} 负责）。
 * <p>
 * 纯 200+值的端点（usage/status/config）直接用 {@code @RequestMapping}
 * 方法返回值表达——值由 Feat Cloud 序列化写出。
 * 鉴权统一在路由级拦截器 {@link tech.smartboot.ferry.controller.admin.AdminInterceptor}
 * （必须登录会话，Bearer 不放行，无凭证 401）——本类不持有任何鉴权逻辑。
 * 本类全部为"方法返回值"形态的端点（body 阶段经拦截器链正常执行）。
 * <p>
 * 配置快照从 {@link ConfigCenter#current()} 读——配置换代后视图立即跟随新
 * 快照。Controller 实例不进 Bean 容器，本类不引用任何数据面 Controller。
 * 类不可声明 final（AOT 为拦截器生成子类）。
 */
@Controller("admin")
public class AdminController {

    @Autowired
    private UsageMetrics usageMetrics;
    @Autowired
    private ConfigCenter configCenter;
    /** 就绪检查用（连接池是否就绪） */
    @Autowired
    private UpstreamClientManager upstreamClientManager;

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
     * {@code GET /admin/status}：运行状态快照。
     */
    @RequestMapping(value = "/status", method = RequestMethod.GET)
    public JSONObject status() {
        FerryConfig config = config();
        JSONObject json = new JSONObject();
        json.put("ready", upstreamClientManager.isReady());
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

    // ------------------------------------------------------------------ 配置快照（视图用）

    /**
     * 当前生效配置快照：从配置中心读（配置换代后立即新鲜——reload 由 ConfigCenter
     * 的 30s 轮询与 CRUD 即时触发驱动，本类纯只读视图）。
     */
    private FerryConfig config() {
        return configCenter.current();
    }

    /**
     * 配置视图：结构与 feat.yaml ferry 段对齐，密钥只露前 4 位 + 掩码。
     */
    private static JSONObject configJson(FerryConfig config) {
        JSONObject root = new JSONObject();
        JSONArray services = new JSONArray();
        for (UpstreamConfig service : config.services().values()) {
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

    private static String mask(String key) {
        if (key == null || key.isEmpty()) {
            return "";
        }
        return key.length() <= 4 ? "****" : key.substring(0, 4) + "****";
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setUsageMetrics(UsageMetrics usageMetrics) {
        this.usageMetrics = usageMetrics;
    }

    public void setConfigCenter(ConfigCenter configCenter) {
        this.configCenter = configCenter;
    }

    public void setUpstreamClientManager(UpstreamClientManager upstreamClientManager) {
        this.upstreamClientManager = upstreamClientManager;
    }
}

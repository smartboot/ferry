package tech.smartboot.ferry.api;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.cloud.annotation.Param;
import tech.smartboot.feat.cloud.annotation.PathParam;
import tech.smartboot.feat.cloud.annotation.interceptor.Interceptors;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;

import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.controller.DbConfigReloader;
import tech.smartboot.ferry.controller.admin.AdminAuthInterceptor;
import tech.smartboot.ferry.controller.admin.AdminSecured;
import tech.smartboot.ferry.instance.GatewayProber;
import tech.smartboot.ferry.persistence.config.Crypto;
import tech.smartboot.ferry.persistence.entity.Provider;
import tech.smartboot.ferry.persistence.mapper.ProviderMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 供应商 CRUD API（DB 模式专属端点）。
 * <p>
 * 路由前缀：{@code /api/v1/providers}（{@code @Controller("api/v1")} + {@code @RequestMapping("/providers")}）。
 * <p>
 * 模式判定：feat.yml 配置 {@code feat.mybatis} 时 Feat Cloud 注入 {@code ProviderMapper}（非 null）。
 * YAML 模式下 mapper 为 null：GET 返回 YAML 快照（只读降级），写操作返回 409 MODE_NOT_SUPPORTED。
 * <p>
 * 网关作用域：本网关与被纳管网关共用同一套接口——请求带 {@code gatewayId} 即转发到该网关
 * 的同名 API（GET/DELETE 从查询串绑定，POST/PUT 从 JSON body 绑定，由 Feat 参数绑定的两个
 * 来源决定）。{@code gatewayId == null} 走本地。转发剥离 gatewayId 防递归（见
 * {@link GatewayProber#relayJson}）。
 */
@Controller("api/v1")
@Interceptors(AdminAuthInterceptor.class)
public class ProviderController implements AdminSecured {

    /** DB 模式注入；YAML 模式为 null（Feat Cloud 未生成该 bean 时 @Autowired 留空） */
    @Autowired
    private ProviderMapper providerMapper;

    @Autowired
    private FerryConfig config;

    /** 供应商变更影响连接池与路由变体池，落库后热更新运行时快照 */
    @Autowired
    private DbConfigReloader dbConfigReloader;

    /** 网关作用域转发（gatewayId != null 时资源操作发给被纳管实例） */
    @Autowired
    private GatewayProber gatewayProber;

    // ------------------------------------------------------------------ GET

    /**
     * {@code GET /api/v1/providers?name=&status=&gatewayId=}：供应商列表（密钥只露前 4 位）。
     * 带 gatewayId 时返回该被纳管网关的列表。
     */
    @RequestMapping(value = "/providers", method = RequestMethod.GET)
    public JSONObject list(@Param("name") String name,
                           @Param("status") String status,
                           @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "GET",
                    GatewayProber.relayQuery("/api/v1/providers", "name", name, "status", status), null);
        }
        if (providerMapper == null) {
            return yamlSnapshotAsProviders();
        }

        List<Provider> providers;
        if (name != null && !name.trim().isEmpty()) {
            Provider p = providerMapper.selectByName(name.trim());
            providers = p != null ? Collections.singletonList(p) : Collections.<Provider>emptyList();
        } else if (status != null && !status.trim().isEmpty()) {
            List<Provider> all = providerMapper.selectAll();
            List<Provider> filtered = new ArrayList<Provider>();
            for (Provider p : all) {
                if (status.trim().equalsIgnoreCase(p.getStatus())) {
                    filtered.add(p);
                }
            }
            providers = filtered;
        } else {
            providers = providerMapper.selectAll();
        }

        JSONObject response = new JSONObject();
        response.put("mode", "db");
        response.put("total", providers.size());

        JSONArray items = new JSONArray();
        for (Provider p : providers) {
            items.add(toJson(p));
        }
        response.put("items", items);
        return response;
    }

    /**
     * {@code GET /api/v1/providers/{id}}：供应商详情。
     */
    @RequestMapping(value = "/providers/{id}", method = RequestMethod.GET)
    public JSONObject detail(@PathParam("id") Long id, @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "GET", "/api/v1/providers/" + id, null);
        }
        if (providerMapper == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "YAML 模式不支持按 ID 查询供应商");
        }
        Provider p = providerMapper.selectById(id);
        if (p == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "供应商不存在: " + id);
        }
        return toJson(p);
    }

    // ------------------------------------------------------------------ POST

    /**
     * {@code POST /api/v1/providers}：创建供应商。
     */
    @RequestMapping(value = "/providers", method = RequestMethod.POST)
    public JSONObject create(JSONObject body) {
        Long gatewayId = body.getLong("gatewayId");
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "POST", "/api/v1/providers", body);
        }
        requireDbMode();
        validateCreate(body);

        Provider provider = new Provider();
        provider.setName(body.getString("name"));
        provider.setProtocol(body.getString("protocol"));
        provider.setBaseUrl(body.getString("baseUrl"));
        String apiKey = body.getString("apiKey");
        provider.setApiKeyEncrypted(apiKey != null && !apiKey.isEmpty() ? Crypto.encrypt(apiKey) : null);
        provider.setTimeoutMs(body.getInteger("timeoutMs") != null ? body.getInteger("timeoutMs") : 120000);
        provider.setMaxConcurrency(body.getInteger("maxConcurrency") != null ? body.getInteger("maxConcurrency") : 500);
        provider.setStatus("active");
        provider.setDescription(body.getString("description"));
        provider.setVendor(normalizeVendor(body.getString("vendor")));

        if (providerMapper.selectByName(provider.getName()) != null) {
            throw new HttpException(HttpStatus.CONFLICT, "供应商名称已存在: " + provider.getName());
        }

        providerMapper.insert(provider);
        triggerReload();

        JSONObject response = toJson(provider);
        response.put("message", "供应商创建成功");
        return response;
    }

    // ------------------------------------------------------------------ PUT

    /**
     * {@code PUT /api/v1/providers/{id}}：更新供应商。
     * apiKey 为 null 或空字符串时不修改密钥（保留原值）。
     */
    @RequestMapping(value = "/providers/{id}", method = RequestMethod.PUT)
    public JSONObject update(@PathParam("id") Long id, JSONObject body) {
        Long gatewayId = body.getLong("gatewayId");
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "PUT", "/api/v1/providers/" + id, body);
        }
        requireDbMode();
        validateUpdate(body);

        Provider existing = providerMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "供应商不存在: " + id);
        }
        if (body.getString("name") != null) {
            Provider conflict = providerMapper.selectByName(body.getString("name"));
            if (conflict != null && !conflict.getId().equals(id)) {
                throw new HttpException(HttpStatus.CONFLICT, "供应商名称已被占用: " + body.getString("name"));
            }
            existing.setName(body.getString("name"));
        }
        if (body.getString("protocol") != null) existing.setProtocol(body.getString("protocol"));
        if (body.getString("baseUrl") != null) existing.setBaseUrl(body.getString("baseUrl"));
        if (body.getString("description") != null) existing.setDescription(body.getString("description"));
        if (body.getString("vendor") != null) existing.setVendor(normalizeVendor(body.getString("vendor")));

        String apiKey = body.getString("apiKey");
        if (apiKey != null && !apiKey.isEmpty()) {
            existing.setApiKeyEncrypted(Crypto.encrypt(apiKey));
        }

        if (body.getInteger("timeoutMs") != null) existing.setTimeoutMs(body.getInteger("timeoutMs"));
        if (body.getInteger("maxConcurrency") != null) existing.setMaxConcurrency(body.getInteger("maxConcurrency"));
        if (body.getString("status") != null) existing.setStatus(body.getString("status"));

        providerMapper.update(existing);
        triggerReload();

        JSONObject response = toJson(existing);
        response.put("message", "供应商更新成功");
        return response;
    }

    // ------------------------------------------------------------------ DELETE

    /**
     * {@code DELETE /api/v1/providers/{id}}：删除供应商（有路由引用时拒绝）。
     */
    @RequestMapping(value = "/providers/{id}", method = RequestMethod.DELETE)
    public JSONObject delete(@PathParam("id") Long id, @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "DELETE", "/api/v1/providers/" + id, null);
        }
        requireDbMode();

        Provider existing = providerMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "供应商不存在: " + id);
        }
        int refs = providerMapper.countReferences(id);
        if (refs > 0) {
            throw new HttpException(HttpStatus.CONFLICT,
                    "供应商 " + existing.getName() + " 被 " + refs + " 处路由引用，先解除引用再删除");
        }

        providerMapper.deleteById(id);
        triggerReload();

        JSONObject response = new JSONObject();
        response.put("message", "供应商已删除: " + existing.getName());
        return response;
    }

    // ------------------------------------------------------------------ 启用/禁用

    /**
     * {@code POST /api/v1/providers/{id}/enable}
     */
    @RequestMapping(value = "/providers/{id}/enable", method = RequestMethod.POST)
    public JSONObject enable(@PathParam("id") Long id, @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "POST", "/api/v1/providers/" + id + "/enable", null);
        }
        requireDbMode();
        Provider existing = providerMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "供应商不存在: " + id);
        }
        providerMapper.updateStatus(id, "active");
        triggerReload();

        JSONObject response = new JSONObject();
        response.put("message", "供应商已启用: " + existing.getName());
        return response;
    }

    /**
     * {@code POST /api/v1/providers/{id}/disable}
     */
    @RequestMapping(value = "/providers/{id}/disable", method = RequestMethod.POST)
    public JSONObject disable(@PathParam("id") Long id, @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "POST", "/api/v1/providers/" + id + "/disable", null);
        }
        requireDbMode();
        Provider existing = providerMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "供应商不存在: " + id);
        }
        providerMapper.updateStatus(id, "disabled");
        triggerReload();

        JSONObject response = new JSONObject();
        response.put("message", "供应商已停用: " + existing.getName());
        return response;
    }

    // ------------------------------------------------------------------ 内部方法

    private void requireDbMode() {
        if (providerMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT,
                    "当前部署为 YAML 配置模式，资源管理需要数据库模式（配置 feat.mybatis 后重启）");
        }
    }

    /**
     * 供应商变更落库后热更新运行时（连接池换代 + 路由表重建）。
     * 失败语义：数据已保存，运行时保持旧快照，重启后生效——显式报 500 提示运维。
     */
    private void triggerReload() {
        try {
            dbConfigReloader.reloadFromDb();
        } catch (RuntimeException e) {
            throw new HttpException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "供应商已保存，但运行时热更新失败（当前仍是旧配置，重启后生效）: " + e.getMessage());
        }
    }

    private JSONObject toJson(Provider p) {
        JSONObject json = new JSONObject();
        json.put("id", p.getId());
        json.put("name", p.getName());
        json.put("protocol", p.getProtocol());
        json.put("baseUrl", p.getBaseUrl());
        // 密钥脱敏：只露前 4 位 + 掩码
        String apiKey = p.getApiKeyEncrypted() != null
                ? Crypto.decrypt(p.getApiKeyEncrypted()) : "";
        json.put("apiKey", apiKey != null && apiKey.length() > 4
                ? apiKey.substring(0, 4) + "****" : (apiKey != null && !apiKey.isEmpty() ? "****" : ""));
        json.put("timeoutMs", p.getTimeoutMs());
        json.put("maxConcurrency", p.getMaxConcurrency());
        json.put("status", p.getStatus());
        json.put("description", p.getDescription());
        json.put("vendor", p.getVendor());
        json.put("createdAt", p.getCreatedAt() != null ? p.getCreatedAt().toString() : null);
        json.put("updatedAt", p.getUpdatedAt() != null ? p.getUpdatedAt().toString() : null);
        return json;
    }

    private JSONObject yamlSnapshotAsProviders() {
        JSONObject response = new JSONObject();
        response.put("mode", "yaml");
        response.put("total", config.services().size());

        JSONArray items = new JSONArray();
        for (tech.smartboot.ferry.config.ServiceConfig service : config.services().values()) {
            JSONObject json = new JSONObject();
            json.put("id", null);
            json.put("name", service.name());
            json.put("protocol", service.protocol());
            json.put("baseUrl", service.baseUrl());
            json.put("apiKey", service.apiKey() != null && service.apiKey().length() > 4
                    ? service.apiKey().substring(0, 4) + "****" : "");
            json.put("timeoutMs", service.timeoutMs());
            json.put("maxConcurrency", service.maxConcurrency());
            json.put("status", "active");
            json.put("description", null);
            json.put("vendor", null);
            json.put("createdAt", null);
            json.put("updatedAt", null);
            items.add(json);
        }
        response.put("items", items);
        return response;
    }

    /** vendor 为纯展示元数据：空串归一为 null */
    private static String normalizeVendor(String vendor) {
        return vendor == null || vendor.trim().isEmpty() ? null : vendor.trim();
    }

    private void validateCreate(JSONObject body) {
        List<String> errors = new ArrayList<String>();
        if (body.getString("name") == null || body.getString("name").trim().isEmpty()) {
            errors.add("name: 供应商名称不能为空");
        }
        if (body.getString("protocol") == null || !tech.smartboot.ferry.protocol.Protocol.supported(body.getString("protocol"))) {
            errors.add("protocol: 只支持 openai / anthropic");
        }
        String baseUrl = body.getString("baseUrl");
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            errors.add("baseUrl: 上游地址不能为空");
        } else if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            errors.add("baseUrl: 必须是 http(s) 地址");
        }
        if (!errors.isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, String.join("; ", errors));
        }
    }

    private void validateUpdate(JSONObject body) {
        String baseUrl = body.getString("baseUrl");
        if (baseUrl != null && !baseUrl.trim().isEmpty()
                && !baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "baseUrl: 必须是 http(s) 地址");
        }
    }

    // Feat Cloud @Autowired 注入用
    public void setProviderMapper(ProviderMapper providerMapper) {
        this.providerMapper = providerMapper;
    }

    public void setConfig(FerryConfig config) {
        this.config = config;
    }

    public void setDbConfigReloader(DbConfigReloader dbConfigReloader) {
        this.dbConfigReloader = dbConfigReloader;
    }

    public void setGatewayProber(GatewayProber gatewayProber) {
        this.gatewayProber = gatewayProber;
    }
}

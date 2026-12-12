package tech.smartboot.ferry.api;

import com.alibaba.fastjson2.JSON;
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
import tech.smartboot.ferry.controller.admin.AdminAuthInterceptor;
import tech.smartboot.ferry.controller.admin.AdminSecured;
import tech.smartboot.ferry.instance.GatewayProber;
import tech.smartboot.ferry.persistence.config.Crypto;
import tech.smartboot.ferry.persistence.entity.GatewayInstance;
import tech.smartboot.ferry.persistence.mapper.GatewayInstanceMapper;

import java.util.List;

/**
 * 网关实例纳管 API（DB 模式专属端点）。
 * <p>
 * 路由前缀：{@code /api/v1/gateway-instances}
 * <p>
 * 管理台（本实例）登记其他 Ferry 网关实例的 OpenAPI 地址 + 管理密钥，之后：
 * <ul>
 *   <li>后台每 30s 轮询探活（{@link GatewayProber}），列表展示在线状态与远端运行状态；</li>
 *   <li>手动逐实例探测（POST {id}/probe）；</li>
 *   <li>远程触发实例配置热更新（POST {id}/reload，透传远端 /admin/reload 响应）。</li>
 * </ul>
 * 纳管是纯管理面数据：不进 FerryConfig 快照、不触发本地热更新（实例不是上游 provider，
 * 与数据面路由无关）。禁用（disable）= 暂停轮询探活，登记保留。
 * <p>
 * adminKey 与 provider 的 api-key 同一口径：AES-256-GCM 加密落库、接口层永不回显、
 * 更新时留空不覆盖（COALESCE）。
 */
@Controller("api/v1")
@Interceptors(AdminAuthInterceptor.class)
public class GatewayInstanceController implements AdminSecured {

    /** 字段名与 MyBatis 集成注册的 Bean 名一致（接口类名首字母小写），@Autowired 按名字解析 */
    @Autowired
    private GatewayInstanceMapper gatewayInstanceMapper;

    @Autowired
    private GatewayProber gatewayProber;

    // ------------------------------------------------------------------ GET

    /**
     * {@code GET /api/v1/gateway-instances}：列表（含最近一次探测结果与远端状态快照）。
     * name/environment/status 均为可选过滤；不发探测（读的是轮询/上次手动探测的落库结果）。
     */
    @RequestMapping(value = "/gateway-instances", method = RequestMethod.GET)
    public JSONObject list(@Param("status") String status, @Param("name") String name,
                           @Param("environment") String environment) {
        requireDbMode();
        List<GatewayInstance> instances = gatewayInstanceMapper.selectAll();
        if (status != null && !status.isEmpty()) {
            instances = filter(instances, i -> status.equals(i.getStatus()));
        }
        if (environment != null && !environment.isEmpty()) {
            instances = filter(instances, i -> environment.equals(i.getEnvironment()));
        }
        if (name != null && !name.isEmpty()) {
            String needle = name.toLowerCase();
            instances = filter(instances, i -> i.getName().toLowerCase().contains(needle)
                    || i.getBaseUrl().toLowerCase().contains(needle));
        }

        JSONObject response = new JSONObject();
        response.put("total", instances.size());
        JSONArray items = new JSONArray();
        for (GatewayInstance instance : instances) {
            items.add(toJson(instance));
        }
        response.put("items", items);
        return response;
    }

    // ------------------------------------------------------------------ POST / PUT / DELETE

    /**
     * {@code POST /api/v1/gateway-instances}：登记实例。
     * <pre>
     * {
     *   "name": "prod-gateway-1",
     *   "baseUrl": "http://10.0.0.8:8080",
     *   "adminKey": "sk-ferry-admin-xxxx",
     *   "environment": "prod",
     *   "description": "生产网关 A"
     * }
     * </pre>
     * adminKey 为该网关 admin.api-keys 之一，加密落库，只在创建响应里以掩码提示。
     */
    @RequestMapping(value = "/gateway-instances", method = RequestMethod.POST)
    public JSONObject create(JSONObject body) {
        requireDbMode();
        String name = body.getString("name");
        String baseUrl = body.getString("baseUrl");
        String adminKey = body.getString("adminKey");
        if (name == null || name.trim().isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "name: 实例名称不能为空");
        }
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "baseUrl: 实例地址不能为空");
        }
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "baseUrl: 必须以 http:// 或 https:// 开头");
        }
        // 管理密钥必填：远端 fail-closed，缺失/错误都是 404——空密钥登记只会得到一个永远离线的实例
        if (adminKey == null || adminKey.trim().isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "adminKey: 管理密钥不能为空（需为该网关 admin.api-keys 之一）");
        }
        String trimmedName = name.trim();
        if (gatewayInstanceMapper.selectByName(trimmedName) != null) {
            throw new HttpException(HttpStatus.CONFLICT, "名称已被占用: " + trimmedName);
        }

        GatewayInstance instance = new GatewayInstance(
                trimmedName,
                baseUrl.trim(),
                Crypto.encrypt(adminKey.trim()),
                trimToNull(body.getString("environment")),
                trimToNull(body.getString("description")));
        gatewayInstanceMapper.insert(instance);

        // 登记后立刻探一次——创建者当场看到"在线/离线 + 状态"，而不是等 30s 轮询
        probeQuietly(instance);
        return toJson(instance);
    }

    /**
     * {@code PUT /api/v1/gateway-instances/{id}}：更新登记信息。
     * adminKey 留空 = 保留原密钥（加密列 COALESCE）；改名/改地址后重新探测一次。
     */
    @RequestMapping(value = "/gateway-instances/{id}", method = RequestMethod.PUT)
    public JSONObject update(@PathParam("id") Long id, JSONObject body) {
        requireDbMode();
        GatewayInstance existing = requireInstance(id);
        if (body.getString("name") != null) {
            String name = body.getString("name").trim();
            if (name.isEmpty()) {
                throw new HttpException(HttpStatus.BAD_REQUEST, "name: 实例名称不能为空");
            }
            GatewayInstance conflict = gatewayInstanceMapper.selectByName(name);
            if (conflict != null && !conflict.getId().equals(id)) {
                throw new HttpException(HttpStatus.CONFLICT, "名称已被占用: " + name);
            }
            existing.setName(name);
        }
        if (body.getString("baseUrl") != null) {
            String baseUrl = body.getString("baseUrl").trim();
            if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
                throw new HttpException(HttpStatus.BAD_REQUEST, "baseUrl: 必须以 http:// 或 https:// 开头");
            }
            existing.setBaseUrl(baseUrl);
        }
        // 留空不覆盖：与供应商 api-key 更新同口径
        String adminKey = body.getString("adminKey");
        if (adminKey != null && !adminKey.trim().isEmpty()) {
            existing.setAdminKeyEncrypted(Crypto.encrypt(adminKey.trim()));
        }
        if (body.containsKey("environment")) {
            existing.setEnvironment(trimToNull(body.getString("environment")));
        }
        if (body.containsKey("description")) {
            existing.setDescription(trimToNull(body.getString("description")));
        }
        gatewayInstanceMapper.update(existing);

        GatewayInstance fresh = gatewayInstanceMapper.selectById(id);
        // 地址/密钥可能变了：更新后重新探测，让列表立即反映真实可达性
        if (fresh != null && "active".equals(fresh.getStatus())) {
            probeQuietly(fresh);
        }
        return toJson(fresh);
    }

    /**
     * {@code DELETE /api/v1/gateway-instances/{id}}：解除纳管（只删登记，不影响远端网关运行）。
     */
    @RequestMapping(value = "/gateway-instances/{id}", method = RequestMethod.DELETE)
    public JSONObject delete(@PathParam("id") Long id) {
        requireDbMode();
        GatewayInstance existing = requireInstance(id);
        gatewayInstanceMapper.deleteById(id);
        JSONObject response = new JSONObject();
        response.put("message", "已解除纳管: " + existing.getName());
        return response;
    }

    // ------------------------------------------------------------------ 启用/禁用

    /**
     * {@code POST /api/v1/gateway-instances/{id}/enable}：恢复纳管（重新参与轮询）。
     */
    @RequestMapping(value = "/gateway-instances/{id}/enable", method = RequestMethod.POST)
    public JSONObject enable(@PathParam("id") Long id) {
        requireDbMode();
        GatewayInstance existing = requireInstance(id);
        gatewayInstanceMapper.updateStatus(id, "active");
        JSONObject r = new JSONObject();
        r.put("message", "已恢复纳管（重新参与探活轮询）: " + existing.getName());
        return r;
    }

    /**
     * {@code POST /api/v1/gateway-instances/{id}/disable}：暂停纳管（停止轮询，登记保留）。
     */
    @RequestMapping(value = "/gateway-instances/{id}/disable", method = RequestMethod.POST)
    public JSONObject disable(@PathParam("id") Long id) {
        requireDbMode();
        GatewayInstance existing = requireInstance(id);
        gatewayInstanceMapper.updateStatus(id, "disabled");
        JSONObject r = new JSONObject();
        r.put("message", "已暂停纳管（停止探活，登记保留）: " + existing.getName());
        return r;
    }

    // ------------------------------------------------------------------ 探测 / 远程 reload / CRUD 透传

    /**
     * {@code POST /api/v1/gateway-instances/{id}/probe}：手动探测一次（同步等待结果）。
     * 探测失败不报 HTTP 错——离线本身就是有效的探测结果，体现在响应字段里。
     */
    @RequestMapping(value = "/gateway-instances/{id}/probe", method = RequestMethod.POST)
    public JSONObject probe(@PathParam("id") Long id) {
        requireDbMode();
        GatewayInstance instance = requireInstance(id);
        try {
            gatewayProber.probe(instance);
        } catch (RuntimeException e) {
            throw new HttpException(HttpStatus.INTERNAL_SERVER_ERROR, "探测失败: " + e.getMessage());
        }
        return toJson(instance);
    }

    /**
     * {@code POST /api/v1/gateway-instances/{id}/reload}：远程触发该网关配置热更新。
     * 透传远端 /admin/reload 的响应（success/message）；远端校验失败它自己的运行时不变，
     * 失败信息原样带回给管理台。
     */
    @RequestMapping(value = "/gateway-instances/{id}/reload", method = RequestMethod.POST)
    public JSONObject reload(@PathParam("id") Long id) {
        requireDbMode();
        GatewayInstance instance = requireInstance(id);
        JSONObject remote;
        try {
            remote = gatewayProber.remoteReload(instance);
        } catch (RuntimeException e) {
            throw new HttpException(HttpStatus.BAD_GATEWAY, e.getMessage());
        }
        JSONObject response = toJson(instance);
        response.put("reload", remote);
        return response;
    }

    /**
     * {@code POST /api/v1/gateway-instances/{id}/relay}：CRUD 透传——管理台页面的
     * "网关作用域"数据源。选中被纳管实例后，供应商/模型 API/消费者的增删改查
     * 都经这里发到该实例的 OpenAPI，写的是<b>它自己的数据库</b>。
     * <p>
     * 请求体：{@code {"method": "GET|POST|PUT|DELETE", "path": "/api/v1/...", "body": {...}}}。
     * 白名单（资源口径）：path 必须以 /api/v1/ 开头且资源段属于
     * providers / models / model-apis / api-keys / model-prices——纳管登记、探测、
     * reload 这类管理台自身端点不接受透传（防递归与越权面）。
     * <p>
     * 远端 200 → 原样返回远端 JSON；远端非 200 → 以远端状态码抛 HttpException
     * （消息为远端错误页正文，前端 HTML 错误页解析对两者同构）。
     */
    @RequestMapping(value = "/gateway-instances/{id}/relay", method = RequestMethod.POST)
    public Object relay(@PathParam("id") Long id, JSONObject body) {
        requireDbMode();
        GatewayInstance instance = requireInstance(id);
        if (!"active".equals(instance.getStatus())) {
            throw new HttpException(HttpStatus.CONFLICT, "实例已暂停纳管，恢复后再操作: " + instance.getName());
        }

        String method = body.getString("method");
        String path = body.getString("path");
        JSONObject payload = body.getJSONObject("body");
        if (method == null || path == null) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "method 与 path 必填");
        }
        method = method.trim().toUpperCase();
        if (!"GET".equals(method) && !"POST".equals(method) && !"PUT".equals(method) && !"DELETE".equals(method)) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "method 只支持 GET/POST/PUT/DELETE");
        }
        assertRelayPath(path);

        String remoteBody;
        try {
            remoteBody = gatewayProber.relay(instance, method, path, payload);
        } catch (GatewayProber.RelayRemoteException e) {
            // 远端业务错误（404 资源不存在 / 409 冲突 / 400 校验失败…）：按远端状态码原样回传
            throw new HttpException(HttpStatus.valueOf(e.remoteStatus()),
                    "[" + instance.getName() + "] " + e.getMessage());
        } catch (RuntimeException e) {
            // 连接失败/超时：实例不可达语义 502
            throw new HttpException(HttpStatus.BAD_GATEWAY, "实例 " + instance.getName() + " 不可达: " + e.getMessage());
        }
        try {
            return JSON.parseObject(remoteBody);
        } catch (RuntimeException e) {
            throw new HttpException(HttpStatus.INTERNAL_SERVER_ERROR, "远端响应不是 JSON: " + remoteBody);
        }
    }

    /**
     * 透传路径白名单：/api/v1/<资源>/... 且资源 ∈ {providers, models, model-apis,
     * api-keys, model-prices}。远端新增资源不自动可管——要放开需在此显式加（用户
     * 选定的资源白名单口径）。
     */
    private static void assertRelayPath(String path) {
        if (path == null) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "path 必填");
        }
        String trimmed = path.trim();
        if (!trimmed.startsWith("/api/v1/")) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "path 必须以 /api/v1/ 开头");
        }
        String rest = trimmed.substring("/api/v1/".length());
        String resource = rest.split("/")[0];
        if (!"providers".equals(resource) && !"models".equals(resource)
                && !"model-apis".equals(resource) && !"api-keys".equals(resource)
                && !"model-prices".equals(resource)) {
            throw new HttpException(HttpStatus.BAD_REQUEST,
                    "资源不在透传白名单内: " + resource + "（仅 providers/models/model-apis/api-keys/model-prices）");
        }
    }

    // ------------------------------------------------------------------ 内部方法

    private void requireDbMode() {
        if (gatewayInstanceMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
    }

    private GatewayInstance requireInstance(Long id) {
        GatewayInstance instance = gatewayInstanceMapper.selectById(id);
        if (instance == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "网关实例不存在: " + id);
        }
        return instance;
    }

    /** 探测失败不当创建/更新失败——登记本身有效，离线结果如实展示在响应里 */
    private void probeQuietly(GatewayInstance instance) {
        try {
            gatewayProber.probe(instance);
        } catch (RuntimeException ignored) {
            // probe 内部已把失败原因写进 last_probe_error
        }
    }

    private static java.util.List<GatewayInstance> filter(java.util.List<GatewayInstance> source,
                                                          java.util.function.Predicate<GatewayInstance> predicate) {
        java.util.List<GatewayInstance> result = new java.util.ArrayList<GatewayInstance>();
        for (GatewayInstance instance : source) {
            if (predicate.test(instance)) {
                result.add(instance);
            }
        }
        return result;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private JSONObject toJson(GatewayInstance instance) {
        JSONObject json = new JSONObject();
        json.put("id", instance.getId());
        json.put("name", instance.getName());
        json.put("baseUrl", instance.getBaseUrl());
        // 只提示密钥已配置与否，绝不回显任何密钥形态
        json.put("adminKeyConfigured", instance.getAdminKeyEncrypted() != null);
        json.put("environment", instance.getEnvironment());
        json.put("description", instance.getDescription());
        json.put("status", instance.getStatus());
        json.put("lastProbeAt", instance.getLastProbeAt() == null ? null : instance.getLastProbeAt().toString());
        json.put("online", instance.getLastProbeOk() != null && instance.getLastProbeOk());
        json.put("lastProbeError", instance.getLastProbeError());
        if (instance.getRemoteStatus() != null) {
            // 远端 /admin/status 快照原样展开（fastjson2 解析失败则丢弃，展示层不背解析债）
            try {
                json.put("remote", com.alibaba.fastjson2.JSON.parseObject(instance.getRemoteStatus()));
            } catch (RuntimeException ignored) {
                json.put("remote", null);
            }
        }
        json.put("createdAt", instance.getCreatedAt() == null ? null : instance.getCreatedAt().toString());
        return json;
    }

    // Feat Cloud @Autowired 注入用
    public void setGatewayInstanceMapper(GatewayInstanceMapper gatewayInstanceMapper) {
        this.gatewayInstanceMapper = gatewayInstanceMapper;
    }

    public void setGatewayProber(GatewayProber gatewayProber) {
        this.gatewayProber = gatewayProber;
    }
}

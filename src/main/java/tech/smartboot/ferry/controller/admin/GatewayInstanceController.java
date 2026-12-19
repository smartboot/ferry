package tech.smartboot.ferry.controller.admin;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.cloud.annotation.Param;
import tech.smartboot.feat.cloud.annotation.PathParam;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.ferry.admin.GatewayProber;
import tech.smartboot.ferry.security.Crypto;
import tech.smartboot.ferry.persistence.entity.GatewayInstanceDO;
import tech.smartboot.ferry.persistence.mapper.GatewayInstanceMapper;

import java.util.List;

/**
 * 网关实例纳管 API（DB 模式专属端点）。
 * <p>
 * 路由前缀：{@code /admin/gateway-instances}——<b>管理台专属面</b>（仅会话鉴权，
 * Bearer 不放行，见 {@link tech.smartboot.ferry.controller.admin.AdminInterceptor}）：实例
 * 登记是管理台自身的生命周期数据，不属于对外承诺的公开 OpenAPI 契约，可随管理台
 * 演化自由调整。
 * <p>
 * 管理台（本实例）登记其他 Ferry 网关实例的 OpenAPI 地址 + 管理密钥，之后：
 * <ul>
 *   <li>后台每 30s 轮询探活（{@link GatewayProber}），列表展示在线状态与远端运行状态；</li>
 *   <li>创建/更新登记后立即探一次，当场看到可达性。</li>
 * </ul>
 * 被纳管实例的<b>资源维护</b>不在本控制器：公开面的五类资源接口
 * （{@code /api/v1/*}，Bearer/会话双通道）请求带 {@code gatewayId} 时由路由级
 * 拦截器转发（见 {@link GatewayProber#relayJson}）。纳管是纯管理面数据：
 * 不进 FerryConfig 快照、不触发本地热更新（实例不是上游 provider，与数据面路由无关）。
 * <p>
 * adminKey 与 provider 的 api-key 同一口径：AES-256-GCM 加密落库、接口层永不回显、
 * 更新时留空不覆盖（COALESCE）。
 */
@Controller("admin")
public class GatewayInstanceController {

    /** 字段名与 MyBatis 集成注册的 Bean 名一致（接口类名首字母小写），@Autowired 按名字解析 */
    @Autowired
    private GatewayInstanceMapper gatewayInstanceMapper;

    @Autowired
    private GatewayProber gatewayProber;

    // ------------------------------------------------------------------ GET

    /**
     * {@code GET /admin/gateway-instances}：列表（含最近一次探测结果与远端状态快照）。
     * name/environment 均为可选过滤；不发探测（读的是后台轮询落库的结果）。
     */
    @RequestMapping(value = "/gateway-instances", method = RequestMethod.GET)
    public JSONObject list(@Param("name") String name, @Param("environment") String environment) {
        requireDbMode();
        List<GatewayInstanceDO> instances = gatewayInstanceMapper.selectAll();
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
        for (GatewayInstanceDO instance : instances) {
            items.add(toJson(instance));
        }
        response.put("items", items);
        return response;
    }

    // ------------------------------------------------------------------ POST / PUT / DELETE

    /**
     * {@code POST /admin/gateway-instances}：登记实例。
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

        GatewayInstanceDO instance = new GatewayInstanceDO(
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
     * {@code PUT /admin/gateway-instances/{id}}：更新登记信息。
     * adminKey 留空 = 保留原密钥（加密列 COALESCE）；改名/改地址后重新探测一次。
     */
    @RequestMapping(value = "/gateway-instances/{id}", method = RequestMethod.PUT)
    public JSONObject update(@PathParam("id") Long id, JSONObject body) {
        requireDbMode();
        GatewayInstanceDO existing = requireInstance(id);
        if (body.getString("name") != null) {
            String name = body.getString("name").trim();
            if (name.isEmpty()) {
                throw new HttpException(HttpStatus.BAD_REQUEST, "name: 实例名称不能为空");
            }
            GatewayInstanceDO conflict = gatewayInstanceMapper.selectByName(name);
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

        GatewayInstanceDO fresh = gatewayInstanceMapper.selectById(id);
        // 地址/密钥可能变了：更新后重新探测，让列表立即反映真实可达性
        if (fresh != null) {
            probeQuietly(fresh);
        }
        return toJson(fresh);
    }

    /**
     * {@code DELETE /admin/gateway-instances/{id}}：解除纳管（只删登记，不影响远端网关运行）。
     */
    @RequestMapping(value = "/gateway-instances/{id}", method = RequestMethod.DELETE)
    public JSONObject delete(@PathParam("id") Long id) {
        requireDbMode();
        GatewayInstanceDO existing = requireInstance(id);
        gatewayInstanceMapper.deleteById(id);
        JSONObject response = new JSONObject();
        response.put("message", "已解除纳管: " + existing.getName());
        return response;
    }

    // ------------------------------------------------------------------ 内部方法

    private void requireDbMode() {
        if (gatewayInstanceMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
    }

    private GatewayInstanceDO requireInstance(Long id) {
        GatewayInstanceDO instance = gatewayInstanceMapper.selectById(id);
        if (instance == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "网关实例不存在: " + id);
        }
        return instance;
    }

    /** 探测失败不当创建/更新失败——登记本身有效，离线结果如实展示在响应里 */
    private void probeQuietly(GatewayInstanceDO instance) {
        try {
            gatewayProber.probe(instance);
        } catch (RuntimeException ignored) {
            // probe 内部已把失败原因写进 last_probe_error
        }
    }

    private static java.util.List<GatewayInstanceDO> filter(java.util.List<GatewayInstanceDO> source,
                                                          java.util.function.Predicate<GatewayInstanceDO> predicate) {
        java.util.List<GatewayInstanceDO> result = new java.util.ArrayList<GatewayInstanceDO>();
        for (GatewayInstanceDO instance : source) {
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

    private JSONObject toJson(GatewayInstanceDO instance) {
        JSONObject json = new JSONObject();
        json.put("id", instance.getId());
        json.put("name", instance.getName());
        json.put("baseUrl", instance.getBaseUrl());
        // 只提示密钥已配置与否，绝不回显任何密钥形态
        json.put("adminKeyConfigured", instance.getAdminKeyEncrypted() != null);
        json.put("environment", instance.getEnvironment());
        json.put("description", instance.getDescription());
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

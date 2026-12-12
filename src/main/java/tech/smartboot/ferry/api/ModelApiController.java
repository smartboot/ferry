package tech.smartboot.ferry.api;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.cloud.annotation.PathParam;
import tech.smartboot.feat.cloud.annotation.Param;
import tech.smartboot.feat.cloud.annotation.interceptor.Interceptors;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;

import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.controller.DbConfigReloader;
import tech.smartboot.ferry.controller.admin.AdminAuthInterceptor;
import tech.smartboot.ferry.controller.admin.AdminSecured;
import tech.smartboot.ferry.instance.GatewayProber;
import tech.smartboot.ferry.persistence.entity.*;
import tech.smartboot.ferry.persistence.mapper.*;

import java.util.ArrayList;
import java.util.List;

/**
 * 模型 API 入口（路由策略）CRUD API（DB 模式专属端点）。
 * <p>
 * 路由前缀：{@code /api/v1/model-apis}
 * <p>
 * 一个 model-api 代表一个业务入口（base-path + 协议），内含：
 * <ul>
 *   <li>多个公开模型（api_models）</li>
 *   <li>每个公开模型对应多个上游变体（route_strategies）</li>
 *   <li>一条 fallback 链（fallback_routes）</li>
 * </ul>
 * 创建/更新采用整体提交语义：先删旧子资源，再插新子资源。
 * <p>
 * 网关作用域：请求带 {@code gatewayId} 即转发到被纳管网关的同名 API（GET/DELETE 从
 * 查询串绑定，POST/PUT 从 JSON body 绑定），null 走本地。
 */
@Controller("api/v1")
@Interceptors(AdminAuthInterceptor.class)
public class ModelApiController implements AdminSecured {

    @Autowired
    private ModelApiMapper modelApiMapper;

    @Autowired
    private ApiModelMapper apiModelMapper;

    @Autowired
    private RouteStrategyMapper routeStrategyMapper;

    @Autowired
    private FallbackRouteMapper fallbackRouteMapper;

    @Autowired
    private ProviderMapper providerMapper;

    @Autowired
    private ModelMapper modelMapper;

    @Autowired
    private SqlSessionFactory sessionFactory;

    @Autowired
    private DbConfigReloader dbConfigReloader;

    /** 网关作用域转发（gatewayId != null 时资源操作发给被纳管实例） */
    @Autowired
    private GatewayProber gatewayProber;

    // ------------------------------------------------------------------ GET

    /**
     * {@code GET /api/v1/model-apis}：列表。
     */
    @RequestMapping(value = "/model-apis", method = RequestMethod.GET)
    public JSONObject list(@Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "GET", "/api/v1/model-apis", null);
        }
        if (modelApiMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        List<ModelApi> apis = modelApiMapper.selectAll();
        JSONObject response = new JSONObject();
        response.put("total", apis.size());

        JSONArray items = new JSONArray();
        for (ModelApi api : apis) {
            items.add(toJson(api, true));
        }
        response.put("items", items);
        return response;
    }

    /**
     * {@code GET /api/v1/model-apis/{id}}：详情（含嵌套的模型 + 路由 + fallback）。
     */
    @RequestMapping(value = "/model-apis/{id}", method = RequestMethod.GET)
    public JSONObject detail(@PathParam("id") Long id, @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "GET", "/api/v1/model-apis/" + id, null);
        }
        if (modelApiMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        ModelApi api = modelApiMapper.selectById(id);
        if (api == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "模型 API 入口不存在: " + id);
        }
        return toJson(api, true);
    }

    // ------------------------------------------------------------------ POST

    /**
     * {@code POST /api/v1/model-apis}：创建模型 API 入口。
     * <p>
     * 请求体结构：
     * <pre>
     * {
     *   "name": "chat",
     *   "protocol": "openai",
     *   "basePath": "/",
     *   "authEnabled": true,
     *   "description": "...",
     *   "models": [
     *     {
     *       "publicName": "gpt-4o",
     *       "routes": [
     *         { "providerId": 1, "modelId": null, "weight": 100 }
     *       ]
     *     }
     *   ],
     *   "fallbacks": [
     *     { "providerId": 2, "modelId": null }
     *   ]
     * }
     * </pre>
     */
    @RequestMapping(value = "/model-apis", method = RequestMethod.POST)
    public JSONObject create(JSONObject body) {
        Long gatewayId = body.getLong("gatewayId");
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "POST", "/api/v1/model-apis", body);
        }
        requireDbMode();
        validateModelApiCreate(body);

        // 路径唯一性（对标阿里云）：同一入口路径只能归属一个模型 API。
        // Ferry 中任何协议都会注册 basePath + /v1/models，因此相同 basePath 的两个入口必然路由冲突，
        // 不拦下会让 RouterTable 启动时抛 urlPattern duplicate、整网关无法启动（与 YAML 侧 ConfigLoader 同口径）。
        String basePath = ModelApiConfig.normalize(body.getString("basePath"));
        assertPathAvailable(basePath, null);

        try (SqlSession session = sessionFactory.openSession(false)) {
            try {
                ModelApiMapper maMapper = session.getMapper(ModelApiMapper.class);
                ApiModelMapper amMapper = session.getMapper(ApiModelMapper.class);
                RouteStrategyMapper rsMapper = session.getMapper(RouteStrategyMapper.class);
                FallbackRouteMapper fbMapper = session.getMapper(FallbackRouteMapper.class);
                ModelMapper modelDirMapper = session.getMapper(ModelMapper.class);

                ModelApi api = new ModelApi(
                        body.getString("name"),
                        body.getString("protocol"),
                        // 与 YAML 侧同一规范化口径："/" 与 null 归一为根路径空串，去尾斜杠
                        basePath,
                        body.getBoolean("authEnabled") != null ? body.getBoolean("authEnabled") : true);
                api.setDescription(body.getString("description"));
                maMapper.insert(api);

                // models + routes
                JSONArray modelsJson = body.getJSONArray("models");
                if (modelsJson != null) {
                    for (int i = 0; i < modelsJson.size(); i++) {
                        JSONObject mj = modelsJson.getJSONObject(i);
                        ApiModel am = new ApiModel(api.getId(), mj.getString("publicName"), i);
                        am.setDescription(mj.getString("description"));
                        amMapper.insert(am);

                        JSONArray routesJson = mj.getJSONArray("routes");
                        if (routesJson != null) {
                            for (int j = 0; j < routesJson.size(); j++) {
                                JSONObject rj = routesJson.getJSONObject(j);
                                RouteStrategyEntity rs = new RouteStrategyEntity(
                                        am.getId(),
                                        rj.getLong("providerId"),
                                        routeModelId(modelDirMapper, rj),
                                        rj.getInteger("weight") != null ? rj.getInteger("weight") : 100,
                                        j);
                                rsMapper.insert(rs);
                            }
                        }
                    }
                }

                // fallbacks
                JSONArray fallbacksJson = body.getJSONArray("fallbacks");
                if (fallbacksJson != null) {
                    for (int i = 0; i < fallbacksJson.size(); i++) {
                        JSONObject fj = fallbacksJson.getJSONObject(i);
                        FallbackRoute fb = new FallbackRoute(
                                api.getId(), fj.getLong("providerId"), fj.getLong("modelId"), i);
                        fbMapper.insert(fb);
                    }
                }

                session.commit();
            } catch (Exception e) {
                session.rollback();
                throw e;
            }
        }

        // 触发 reload（让新配置在数据面生效）
        triggerReload();

        ModelApi created = modelApiMapper.selectByName(body.getString("name"));
        return toJson(created, true);
    }

    // ------------------------------------------------------------------ PUT

    /**
     * {@code PUT /api/v1/model-apis/{id}}：更新（整体替换 models + routes + fallbacks）。
     */
    @RequestMapping(value = "/model-apis/{id}", method = RequestMethod.PUT)
    public JSONObject update(@PathParam("id") Long id, JSONObject body) {
        Long gatewayId = body.getLong("gatewayId");
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "PUT", "/api/v1/model-apis/" + id, body);
        }
        requireDbMode();

        ModelApi existing = modelApiMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "模型 API 入口不存在: " + id);
        }

        if (body.getString("name") != null) {
            ModelApi conflict = modelApiMapper.selectByName(body.getString("name"));
            if (conflict != null && !conflict.getId().equals(id)) {
                throw new HttpException(HttpStatus.CONFLICT, "名称已被占用: " + body.getString("name"));
            }
            existing.setName(body.getString("name"));
        }
        if (body.getString("protocol") != null) existing.setProtocol(body.getString("protocol"));
        if (body.getString("basePath") != null) {
            String basePath = ModelApiConfig.normalize(body.getString("basePath"));
            assertPathAvailable(basePath, id);
            existing.setBasePath(basePath);
        }
        if (body.getBoolean("authEnabled") != null) existing.setAuthEnabled(body.getBoolean("authEnabled"));
        if (body.getString("description") != null) existing.setDescription(body.getString("description"));
        if (body.getString("status") != null) existing.setStatus(body.getString("status"));

        try (SqlSession session = sessionFactory.openSession(false)) {
            try {
                // 更新 api 本身
                ModelApiMapper maMapper = session.getMapper(ModelApiMapper.class);
                maMapper.update(existing);

                // 整体替换子资源：先删后插
                ApiModelMapper amMapper = session.getMapper(ApiModelMapper.class);
                RouteStrategyMapper rsMapper = session.getMapper(RouteStrategyMapper.class);
                FallbackRouteMapper fbMapper = session.getMapper(FallbackRouteMapper.class);
                ModelMapper modelDirMapper = session.getMapper(ModelMapper.class);

                amMapper.deleteByApi(id);
                // cascade 会自动删除关联的 route_strategies

                // 重新插入 models + routes
                JSONArray modelsJson = body.getJSONArray("models");
                if (modelsJson != null) {
                    for (int i = 0; i < modelsJson.size(); i++) {
                        JSONObject mj = modelsJson.getJSONObject(i);
                        ApiModel am = new ApiModel(id, mj.getString("publicName"), i);
                        amMapper.insert(am);

                        JSONArray routesJson = mj.getJSONArray("routes");
                        if (routesJson != null) {
                            for (int j = 0; j < routesJson.size(); j++) {
                                JSONObject rj = routesJson.getJSONObject(j);
                                RouteStrategyEntity rs = new RouteStrategyEntity(
                                        am.getId(),
                                        rj.getLong("providerId"),
                                        routeModelId(modelDirMapper, rj),
                                        rj.getInteger("weight") != null ? rj.getInteger("weight") : 100,
                                        j);
                                rsMapper.insert(rs);
                            }
                        }
                    }
                }

                // fallbacks
                fbMapper.deleteByApi(id);
                JSONArray fallbacksJson = body.getJSONArray("fallbacks");
                if (fallbacksJson != null) {
                    for (int i = 0; i < fallbacksJson.size(); i++) {
                        JSONObject fj = fallbacksJson.getJSONObject(i);
                        FallbackRoute fb = new FallbackRoute(
                                id, fj.getLong("providerId"), fj.getLong("modelId"), i);
                        fbMapper.insert(fb);
                    }
                }

                session.commit();
            } catch (Exception e) {
                session.rollback();
                throw e;
            }
        }

        triggerReload();
        return toJson(modelApiMapper.selectById(id), true);
    }

    // ------------------------------------------------------------------ DELETE

    /**
     * {@code DELETE /api/v1/model-apis/{id}}：删除入口（CASCADE 删除子资源）。
     */
    @RequestMapping(value = "/model-apis/{id}", method = RequestMethod.DELETE)
    public JSONObject delete(@PathParam("id") Long id, @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "DELETE", "/api/v1/model-apis/" + id, null);
        }
        requireDbMode();
        ModelApi existing = modelApiMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "模型 API 入口不存在: " + id);
        }
        modelApiMapper.deleteById(id);
        triggerReload();

        JSONObject response = new JSONObject();
        response.put("message", "模型 API 入口已删除: " + existing.getName());
        return response;
    }

    // ------------------------------------------------------------------ 启用/禁用

    @RequestMapping(value = "/model-apis/{id}/enable", method = RequestMethod.POST)
    public JSONObject enable(@PathParam("id") Long id, @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "POST", "/api/v1/model-apis/" + id + "/enable", null);
        }
        requireDbMode();
        ModelApi existing = modelApiMapper.selectById(id);
        if (existing == null) throw new HttpException(HttpStatus.NOT_FOUND, "入口不存在: " + id);
        modelApiMapper.updateStatus(id, "active");
        triggerReload();
        JSONObject r = new JSONObject();
        r.put("message", "已启用: " + existing.getName());
        return r;
    }

    @RequestMapping(value = "/model-apis/{id}/disable", method = RequestMethod.POST)
    public JSONObject disable(@PathParam("id") Long id, @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "POST", "/api/v1/model-apis/" + id + "/disable", null);
        }
        requireDbMode();
        ModelApi existing = modelApiMapper.selectById(id);
        if (existing == null) throw new HttpException(HttpStatus.NOT_FOUND, "入口不存在: " + id);
        modelApiMapper.updateStatus(id, "disabled");
        triggerReload();
        JSONObject r = new JSONObject();
        r.put("message", "已停用: " + existing.getName());
        return r;
    }

    // ------------------------------------------------------------------ 内部方法

    private void requireDbMode() {
        if (modelApiMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
    }

    /**
     * 路径唯一性校验：normalized basePath 不能与其他入口重复（excludeId 为更新场景排除自身）。
     */
    private void assertPathAvailable(String basePath, Long excludeId) {
        for (ModelApi other : modelApiMapper.selectAll()) {
            if (excludeId != null && excludeId.equals(other.getId())) {
                continue;
            }
            if (ModelApiConfig.normalize(other.getBasePath()).equals(basePath)) {
                throw new HttpException(HttpStatus.CONFLICT,
                        "base-path 重复: " + (basePath.isEmpty() ? "/" : basePath)
                                + "（同一入口路径只能归属一个模型 API，已被 " + other.getName() + " 占用）");
            }
        }
    }

    private void validateModelApiCreate(JSONObject body) {
        List<String> errors = new ArrayList<String>();
        if (body.getString("name") == null || body.getString("name").trim().isEmpty()) {
            errors.add("name: 入口名称不能为空");
        }
        String protocol = body.getString("protocol");
        if (protocol == null || !tech.smartboot.ferry.protocol.Protocol.supported(protocol)) {
            errors.add("protocol: 只支持 openai / anthropic");
        }
        String basePath = body.getString("basePath");
        if (basePath != null && !basePath.isEmpty() && !basePath.startsWith("/")) {
            errors.add("basePath: 必须以 / 开头（留空表示根路径）");
        }
        JSONArray models = body.getJSONArray("models");
        if (models == null || models.isEmpty()) {
            errors.add("models: 至少需要一个模型条目");
        } else {
            for (int i = 0; i < models.size(); i++) {
                JSONObject mj = models.getJSONObject(i);
                if (mj.getString("publicName") == null || mj.getString("publicName").trim().isEmpty()) {
                    errors.add("models[" + i + "].publicName: 不能为空");
                }
                JSONArray routes = mj.getJSONArray("routes");
                if (routes == null || routes.isEmpty()) {
                    errors.add("models[" + i + "].routes: 至少需要一个路由变体");
                } else {
                    for (int j = 0; j < routes.size(); j++) {
                        JSONObject rj = routes.getJSONObject(j);
                        if (rj.getLong("providerId") == null) {
                            errors.add("models[" + i + "].routes[" + j + "].providerId: 不能为空");
                        } else if (providerMapper.selectById(rj.getLong("providerId")) == null) {
                            errors.add("models[" + i + "].routes[" + j + "].providerId: 供应商不存在");
                        }
                    }
                }
            }
        }
        if (!errors.isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, String.join("; ", errors));
        }
    }

    /**
     * 路由/兜底条目的上游模型解析。两种写法：
     * <ul>
     *   <li>{@code "model": "glm-5.2"}——模型名（管理台主用口径）：在该供应商名下
     *       select-or-create 目录条目后取 id，目录不需要预先维护；</li>
     *   <li>{@code "modelId": 3}——直接引用目录 id（脚本/API 兼容口径）。</li>
     * </ul>
     * 都缺省 = 透传（null，沿用请求模型名）。与 YAML 种子导入同一解析规则
     * （{@link tech.smartboot.ferry.persistence.config.ConfigBridge#upstreamModelId}）。
     */
    private static Long routeModelId(ModelMapper modelMapper, JSONObject entry) {
        String modelName = entry.getString("model");
        if (modelName != null && !modelName.trim().isEmpty()) {
            return tech.smartboot.ferry.persistence.config.ConfigBridge.upstreamModelId(
                    modelMapper, entry.getLong("providerId"), modelName.trim());
        }
        return entry.getLong("modelId");
    }

    private JSONObject toJson(ModelApi api, boolean includeChildren) {
        JSONObject json = new JSONObject();
        json.put("id", api.getId());
        json.put("name", api.getName());
        json.put("protocol", api.getProtocol());
        json.put("basePath", api.getBasePath());
        json.put("authEnabled", api.getAuthEnabled());
        json.put("description", api.getDescription());
        json.put("status", api.getStatus());

        if (includeChildren) {
            // models + routes
            List<ApiModel> models = apiModelMapper.selectByApi(api.getId());
            JSONArray modelsJson = new JSONArray();
            for (ApiModel am : models) {
                JSONObject mj = new JSONObject();
                mj.put("id", am.getId());
                mj.put("publicName", am.getPublicName());
                mj.put("description", am.getDescription());
                mj.put("position", am.getPosition());

                List<RouteStrategyEntity> routes = routeStrategyMapper.selectByApiModel(am.getId());
                JSONArray routesJson = new JSONArray();
                for (RouteStrategyEntity rs : routes) {
                    JSONObject rj = new JSONObject();
                    rj.put("id", rs.getId());
                    rj.put("providerId", rs.getProviderId());
                    rj.put("providerName", rs.getProviderName());
                    rj.put("modelId", rs.getModelId());
                    rj.put("modelName", rs.getModelName());
                    rj.put("weight", rs.getWeight());
                    rj.put("position", rs.getPosition());
                    routesJson.add(rj);
                }
                mj.put("routes", routesJson);
                modelsJson.add(mj);
            }
            json.put("models", modelsJson);

            // fallbacks
            List<FallbackRoute> fallbacks = fallbackRouteMapper.selectByApi(api.getId());
            JSONArray fallbacksJson = new JSONArray();
            for (FallbackRoute fb : fallbacks) {
                JSONObject fj = new JSONObject();
                fj.put("id", fb.getId());
                fj.put("providerId", fb.getProviderId());
                fj.put("providerName", fb.getProviderName());
                fj.put("modelId", fb.getModelId());
                fj.put("modelName", fb.getModelName());
                fj.put("position", fb.getPosition());
                fallbacksJson.add(fj);
            }
            json.put("fallbacks", fallbacksJson);
        }

        return json;
    }

    /**
     * 触发 FerryConfig 从 DB 热更新（连接池 + 路由表整体换代，在途请求持旧引用收尾）。
     * 消费者鉴权不依赖它（逐请求查库），这里刷新的是路由/变体池/连接池。
     * 失败语义：数据已落库，运行时保持旧快照，重启后生效——显式报 500 提示运维。
     */
    private void triggerReload() {
        try {
            dbConfigReloader.reloadFromDb();
        } catch (RuntimeException e) {
            throw new HttpException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "配置已保存，但运行时热更新失败（当前仍是旧配置，重启后生效）: " + e.getMessage());
        }
    }

    // Feat Cloud @Autowired 注入用
    public void setModelApiMapper(ModelApiMapper modelApiMapper) { this.modelApiMapper = modelApiMapper; }
    public void setApiModelMapper(ApiModelMapper apiModelMapper) { this.apiModelMapper = apiModelMapper; }
    public void setRouteStrategyMapper(RouteStrategyMapper routeStrategyMapper) { this.routeStrategyMapper = routeStrategyMapper; }
    public void setFallbackRouteMapper(FallbackRouteMapper fallbackRouteMapper) { this.fallbackRouteMapper = fallbackRouteMapper; }
    public void setProviderMapper(ProviderMapper providerMapper) { this.providerMapper = providerMapper; }
    public void setModelMapper(ModelMapper modelMapper) { this.modelMapper = modelMapper; }
    public void setSessionFactory(SqlSessionFactory sessionFactory) { this.sessionFactory = sessionFactory; }
    public void setDbConfigReloader(DbConfigReloader dbConfigReloader) { this.dbConfigReloader = dbConfigReloader; }

    public void setGatewayProber(GatewayProber gatewayProber) { this.gatewayProber = gatewayProber; }
}

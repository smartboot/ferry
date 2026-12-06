package tech.smartboot.ferry.persistence.config;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import tech.smartboot.ferry.config.AdminConfig;
import tech.smartboot.ferry.config.FallbackConfig;
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.config.ModelConfig;
import tech.smartboot.ferry.config.RouteStrategy;
import tech.smartboot.ferry.config.ServiceConfig;
import tech.smartboot.ferry.persistence.entity.*;
import tech.smartboot.ferry.persistence.mapper.*;

import tech.smartboot.ferry.metrics.KeyHasher;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DB ↔ FerryConfig 的双向转换。
 * <p>
 * 职责：
 * <ul>
 *   <li>{@link #loadFromDb}：DB 查询结果 → FerryConfig 快照（数据面读这个）</li>
 *   <li>{@link #seedFromYaml}：ferry.yaml → DB 种子导入（首次启动 DB 为空时）</li>
 * </ul>
 * <p>
 * 铁律：{@link FerryConfig} 结构不变——路由层和转发层只认快照，
 * 永远不知道数据来自 YAML 还是 DB（phase-1-backend.md §5.1）。
 */
public final class ConfigBridge {
    private final SqlSessionFactory sqlSessionFactory;

    public ConfigBridge(SqlSessionFactory sqlSessionFactory) {
        this.sqlSessionFactory = sqlSessionFactory;
    }

    // ------------------------------------------------------------------ DB → FerryConfig

    /**
     * 从 DB 读取全部配置，组装为 FerryConfig 快照。
     * provider 的 api_key 从加密字段解密后放入 ServiceConfig。
     */
    public FerryConfig loadFromDb() {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            ProviderMapper providerMapper = session.getMapper(ProviderMapper.class);
            ModelApiMapper modelApiMapper = session.getMapper(ModelApiMapper.class);
            ApiModelMapper apiModelMapper = session.getMapper(ApiModelMapper.class);
            RouteStrategyMapper routeMapper = session.getMapper(RouteStrategyMapper.class);
            FallbackRouteMapper fallbackMapper = session.getMapper(FallbackRouteMapper.class);

            // providers
            Map<String, ServiceConfig> services = new LinkedHashMap<String, ServiceConfig>();
            Map<Long, Provider> providerById = new HashMap<Long, Provider>();
            for (Provider provider : providerMapper.selectAll()) {
                if (!"active".equals(provider.getStatus())) {
                    continue;
                }
                providerById.put(provider.getId(), provider);
                String apiKey = provider.getApiKeyEncrypted() != null
                        ? Crypto.decrypt(provider.getApiKeyEncrypted()) : "";
                services.put(provider.getName(), new ServiceConfig(
                        provider.getName(), provider.getProtocol(), provider.getBaseUrl(),
                        apiKey == null ? "" : apiKey,
                        provider.getTimeoutMs() != null ? provider.getTimeoutMs() : 120000,
                        provider.getMaxConcurrency() != null ? provider.getMaxConcurrency() : 500));
            }

            // model_apis + api_models + route_strategies + fallback_routes
            List<ModelApiConfig> modelApis = new ArrayList<ModelApiConfig>();
            List<ApiModel> allApiModels = apiModelMapper.selectAll();
            List<RouteStrategyEntity> allRoutes = routeMapper.selectAll();
            List<FallbackRoute> allFallbacks = fallbackMapper.selectAll();

            Map<Long, List<ApiModel>> modelsByApi = new HashMap<Long, List<ApiModel>>();
            for (ApiModel m : allApiModels) {
                List<ApiModel> list = modelsByApi.get(m.getApiId());
                if (list == null) {
                    list = new ArrayList<ApiModel>();
                    modelsByApi.put(m.getApiId(), list);
                }
                list.add(m);
            }

            Map<Long, List<RouteStrategyEntity>> routesByModel = new HashMap<Long, List<RouteStrategyEntity>>();
            for (RouteStrategyEntity r : allRoutes) {
                List<RouteStrategyEntity> list = routesByModel.get(r.getApiModelId());
                if (list == null) {
                    list = new ArrayList<RouteStrategyEntity>();
                    routesByModel.put(r.getApiModelId(), list);
                }
                list.add(r);
            }

            for (ModelApi api : modelApiMapper.selectAll()) {
                if (!"active".equals(api.getStatus())) {
                    continue;
                }

                List<ModelConfig> models = new ArrayList<ModelConfig>();
                List<ApiModel> apiModels = modelsByApi.get(api.getId());
                if (apiModels != null) {
                    for (ApiModel am : apiModels) {
                        List<RouteStrategy> variants = new ArrayList<RouteStrategy>();
                        List<RouteStrategyEntity> routes = routesByModel.get(am.getId());
                        if (routes != null) {
                            for (RouteStrategyEntity r : routes) {
                                Provider provider = providerById.get(r.getProviderId());
                                if (provider == null) {
                                    continue; // provider 被禁用/删除——路由跳过
                                }
                                // model_id NULL = 透传 public_name；否则用 models 表里的名字
                                String upstreamModel = r.getModelName() != null
                                        ? r.getModelName() : am.getPublicName();
                                variants.add(new RouteStrategy(provider.getName(), upstreamModel, r.getWeight()));
                            }
                        }
                        if (!variants.isEmpty()) {
                            models.add(new ModelConfig(am.getPublicName(), variants));
                        }
                    }
                }

                if (models.isEmpty()) {
                    continue; // 没有可用模型的入口不注册
                }

                List<FallbackConfig> fallback = new ArrayList<FallbackConfig>();
                List<FallbackRoute> fallbacks = allFallbacks; // 全量，按 apiId 过滤
                for (FallbackRoute fr : fallbacks) {
                    if (!fr.getApiId().equals(api.getId())) {
                        continue;
                    }
                    Provider provider = providerById.get(fr.getProviderId());
                    if (provider == null) {
                        continue;
                    }
                    // model_id NULL = 沿用客户端请求模型名（空串语义）
                    String model = fr.getModelName() != null ? fr.getModelName() : "";
                    fallback.add(new FallbackConfig(provider.getName(), model));
                }

                // API Keys（DB 模式下鉴权走 hash 表——快照里放空列表，由 ModelApiHandler 直接查库）
                List<String> apiKeys = new ArrayList<String>();

                modelApis.add(new ModelApiConfig(api.getName(), api.getProtocol(),
                        api.getBasePath(), apiKeys, models, fallback));
            }

            FerryConfig config = new FerryConfig();
            config.populate(services, modelApis, new AdminConfig(new ArrayList<String>()));
            return config;
        }
    }

    // ------------------------------------------------------------------ YAML → DB

    /**
     * 首次启动时把 ferry.yaml 的内容导入 DB（幂等：按 name 匹配，已存在则跳过）。
     *
     * @return 导入的条目数（providers + model_apis），用于日志
     */
    public int seedFromYaml(FerryConfig yamlConfig) {
        int imported = 0;
        try (SqlSession session = sqlSessionFactory.openSession(false)) {
            try {
                ProviderMapper providerMapper = session.getMapper(ProviderMapper.class);
                ModelApiMapper modelApiMapper = session.getMapper(ModelApiMapper.class);
                ApiModelMapper apiModelMapper = session.getMapper(ApiModelMapper.class);
                RouteStrategyMapper routeMapper = session.getMapper(RouteStrategyMapper.class);
                FallbackRouteMapper fallbackMapper = session.getMapper(FallbackRouteMapper.class);
                ApiKeyMapper apiKeyMapper = session.getMapper(ApiKeyMapper.class);

                // 1. services → providers
                Map<String, Long> providerIdByName = new HashMap<String, Long>();
                for (ServiceConfig service : yamlConfig.services().values()) {
                    Provider existing = providerMapper.selectByName(service.name());
                    if (existing != null) {
                        providerIdByName.put(service.name(), existing.getId());
                        continue;
                    }
                    Provider provider = new Provider(
                            service.name(), service.protocol(), service.baseUrl(),
                            Crypto.encrypt(service.apiKey()),
                            service.timeoutMs(), service.maxConcurrency());
                    providerMapper.insert(provider);
                    providerIdByName.put(service.name(), provider.getId());
                    imported++;
                }

                // 2. model-apis → model_apis + api_models + route_strategies + fallback_routes
                for (ModelApiConfig api : yamlConfig.modelApis()) {
                    ModelApi existing = modelApiMapper.selectByName(api.name());
                    if (existing != null) {
                        continue;
                    }
                    ModelApi modelApi = new ModelApi(api.name(), api.protocol(),
                            api.basePath(), api.authEnabled());
                    modelApiMapper.insert(modelApi);
                    imported++;

                    for (ModelConfig model : api.models()) {
                        ApiModel apiModel = new ApiModel(modelApi.getId(), model.name(), 0);
                        apiModelMapper.insert(apiModel);

                        for (RouteStrategy route : model.variants()) {
                            Long providerId = providerIdByName.get(route.provider());
                            if (providerId == null) {
                                continue;
                            }
                            RouteStrategyEntity r = new RouteStrategyEntity(
                                    apiModel.getId(), providerId, null, route.weight(), 0);
                            routeMapper.insert(r);
                        }
                    }

                    for (FallbackConfig fb : api.fallback()) {
                        Long providerId = providerIdByName.get(fb.provider());
                        if (providerId == null) {
                            continue;
                        }
                        FallbackRoute route = new FallbackRoute(
                                modelApi.getId(), providerId, null, 0);
                        fallbackMapper.insert(route);
                    }

                    // 3. api-keys → api_keys（hash 存储；明文丢弃）
                    for (String rawKey : api.apiKeys()) {
                        String hash = KeyHasher.sha256Hex(rawKey);
                        ApiKey key = new ApiKey("imported", hash, rawKey.substring(0, Math.min(8, rawKey.length())), modelApi.getId());
                        apiKeyMapper.insert(key);
                    }
                }

                session.commit();
            } catch (Exception e) {
                session.rollback();
                throw new RuntimeException("YAML 种子导入失败: " + e.getMessage(), e);
            }
        }
        return imported;
    }

    /**
     * DB 是否需要种子导入（providers 表为空时）。
     */
    public boolean needsSeed() {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            ProviderMapper providerMapper = session.getMapper(ProviderMapper.class);
            return providerMapper.count() == 0;
        }
    }
}

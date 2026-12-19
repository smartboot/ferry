package tech.smartboot.ferry.persistence;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import tech.smartboot.ferry.config.AdminConfig;
import tech.smartboot.ferry.config.FallbackConfig;
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.config.ModelConfig;
import tech.smartboot.ferry.config.RouteStrategy;
import tech.smartboot.ferry.config.UpstreamConfig;
import tech.smartboot.ferry.security.Crypto;
import tech.smartboot.ferry.security.KeyHasher;
import tech.smartboot.ferry.persistence.entity.*;
import tech.smartboot.ferry.persistence.mapper.*;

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
 *   <li>{@link #needsSeed}：DB 为空时返回 true</li>
 * </ul>
 * <p>
 * 铁律：{@link FerryConfig} 结构不变——路由层和转发层只认快照，
 * 永远不知道数据来自 YAML 还是 DB（phase-1a-scenario-backend.md §4）。
 */
public final class ConfigBridge {
    private final SqlSessionFactory sqlSessionFactory;

    /** 与 ModelPrices.SEP 同一不可见分隔符（维度拼接约定） */
    private static final String PRICE_SEP = "\u0001";

    public ConfigBridge(SqlSessionFactory sqlSessionFactory) {
        this.sqlSessionFactory = sqlSessionFactory;
    }

    // ------------------------------------------------------------------ DB → FerryConfig

    /**
     * 从 DB 读取全部配置，组装为 FerryConfig 快照。
     * provider 的 api_key 从加密字段解密后放入 UpstreamConfig。
     * <p>
     * admin 段不在 DB——管理面密钥永远来自 ferry.yaml（运维凭证不入业务库），
     * 由调用方解析后传入（启动与 reload 各自读一次，改 yaml 里 admin.api-keys
     * 后 reload 即时生效）。
     */
    public FerryConfig loadFromDb(AdminConfig admin) {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            ProviderMapper providerMapper = session.getMapper(ProviderMapper.class);
            ModelApiMapper modelApiMapper = session.getMapper(ModelApiMapper.class);
            ApiModelMapper apiModelMapper = session.getMapper(ApiModelMapper.class);
            RouteStrategyMapper routeMapper = session.getMapper(RouteStrategyMapper.class);
            FallbackRouteMapper fallbackMapper = session.getMapper(FallbackRouteMapper.class);

            // providers
            Map<String, UpstreamConfig> services = new LinkedHashMap<String, UpstreamConfig>();
            Map<Long, ProviderDO> providerById = new HashMap<Long, ProviderDO>();
            for (ProviderDO provider : providerMapper.selectAll()) {
                if (!"active".equals(provider.getStatus())) {
                    continue;
                }
                providerById.put(provider.getId(), provider);
                String apiKey = provider.getApiKeyEncrypted() != null
                        ? Crypto.decrypt(provider.getApiKeyEncrypted()) : "";
                services.put(provider.getName(), new UpstreamConfig(
                        provider.getName(), provider.getProtocol(), provider.getBaseUrl(),
                        apiKey == null ? "" : apiKey,
                        provider.getTimeoutMs() != null ? provider.getTimeoutMs() : 120000,
                        provider.getMaxConcurrency() != null ? provider.getMaxConcurrency() : 500));
            }

            // model_apis + api_models + route_strategies + fallback_routes
            List<ModelApiConfig> modelApis = new ArrayList<ModelApiConfig>();
            List<ApiModelDO> allApiModels = apiModelMapper.selectAll();
            List<RouteStrategyDO> allRoutes = routeMapper.selectAll();

            Map<Long, List<ApiModelDO>> modelsByApi = new HashMap<Long, List<ApiModelDO>>();
            for (ApiModelDO m : allApiModels) {
                List<ApiModelDO> list = modelsByApi.get(m.getApiId());
                if (list == null) {
                    list = new ArrayList<ApiModelDO>();
                    modelsByApi.put(m.getApiId(), list);
                }
                list.add(m);
            }

            Map<Long, List<RouteStrategyDO>> routesByModel = new HashMap<Long, List<RouteStrategyDO>>();
            for (RouteStrategyDO r : allRoutes) {
                List<RouteStrategyDO> list = routesByModel.get(r.getApiModelId());
                if (list == null) {
                    list = new ArrayList<RouteStrategyDO>();
                    routesByModel.put(r.getApiModelId(), list);
                }
                list.add(r);
            }

            for (ModelApiDO api : modelApiMapper.selectAll()) {
                if (!"active".equals(api.getStatus())) {
                    continue;
                }

                List<ModelConfig> models = new ArrayList<ModelConfig>();
                List<ApiModelDO> apiModels = modelsByApi.get(api.getId());
                if (apiModels != null) {
                    for (ApiModelDO am : apiModels) {
                        List<RouteStrategy> variants = new ArrayList<RouteStrategy>();
                        List<RouteStrategyDO> routes = routesByModel.get(am.getId());
                        if (routes != null) {
                            for (RouteStrategyDO r : routes) {
                                ProviderDO provider = providerById.get(r.getProviderId());
                                if (provider == null) {
                                    continue;
                                }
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
                    continue;
                }

                List<FallbackConfig> fallback = new ArrayList<FallbackConfig>();
                for (FallbackRouteDO fr : fallbackMapper.selectByApi(api.getId())) {
                    ProviderDO provider = providerById.get(fr.getProviderId());
                    if (provider == null) {
                        continue;
                    }
                    String model = fr.getModelName() != null ? fr.getModelName() : "";
                    fallback.add(new FallbackConfig(provider.getName(), model));
                }

                // DB 模式消费者鉴权为逐请求查 api_keys（创建/禁用/吊销/过期实时生效，
                // 见 ModelApiHandler.authorized），快照不持有 key 列表；
                // authEnabled 读列：开启但未配置 key = fail-closed（对标阿里云"开启后未配置授权关系将无法访问"）。
                modelApis.add(new ModelApiConfig(api.getName(), api.getProtocol(),
                        api.getBasePath(), api.getAuthEnabled() != null && api.getAuthEnabled(),
                        new ArrayList<String>(), models, fallback));
            }

            FerryConfig config = new FerryConfig();
            config.load(services, modelApis, admin);
            return config;
        }
    }

    // ------------------------------------------------------------------ YAML → DB

    /**
     * 首次启动时把 ferry.yaml 的内容导入 DB（幂等：按 name 匹配，已存在则跳过）。
     * <p>
     * YAML 变体的 {@code upstreamModel}（上游真实模型名）在 DB 侧由 {@code models} 目录表
     * 表达：为每个非空 upstreamModel 在该 provider 名下 select-or-create 一条 models 记录，
     * route_strategies/fallback_routes 通过 model_id 引用；省略 upstreamModel = 透传语义
     * （model_id 为 null，沿用公开模型名）。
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
                ModelMapper modelMapper = session.getMapper(ModelMapper.class);

                // 1. services → providers
                Map<String, Long> providerIdByName = new HashMap<String, Long>();
                for (UpstreamConfig service : yamlConfig.services().values()) {
                    ProviderDO existing = providerMapper.selectByName(service.name());
                    if (existing != null) {
                        providerIdByName.put(service.name(), existing.getId());
                        continue;
                    }
                    ProviderDO provider = new ProviderDO(
                            service.name(), service.protocol(), service.baseUrl(),
                            Crypto.encrypt(service.apiKey()),
                            service.timeoutMs(), service.maxConcurrency());
                    providerMapper.insert(provider);
                    providerIdByName.put(service.name(), provider.getId());
                    imported++;
                }

                // 2. model-apis → model_apis + api_models + route_strategies + fallback_routes
                for (ModelApiConfig api : yamlConfig.modelApis()) {
                    ModelApiDO existing = modelApiMapper.selectByName(api.name());
                    if (existing != null) {
                        continue;
                    }
                    ModelApiDO modelApi = new ModelApiDO(api.name(), api.protocol(),
                            api.basePath(), api.authEnabled());
                    modelApiMapper.insert(modelApi);
                    imported++;

                    for (ModelConfig model : api.models()) {
                        ApiModelDO am = new ApiModelDO(modelApi.getId(), model.name(), 0);
                        apiModelMapper.insert(am);

                        for (RouteStrategy route : model.variants()) {
                            Long providerId = providerIdByName.get(route.provider());
                            if (providerId == null) {
                                continue;
                            }
                            RouteStrategyDO r = new RouteStrategyDO(
                                    am.getId(), providerId,
                                    upstreamModelId(modelMapper, providerId, route.upstreamModel()),
                                    route.weight(), 0);
                            routeMapper.insert(r);
                        }
                    }

                    for (FallbackConfig fb : api.fallback()) {
                        Long providerId = providerIdByName.get(fb.provider());
                        if (providerId == null) {
                            continue;
                        }
                        FallbackRouteDO route = new FallbackRouteDO(
                                modelApi.getId(), providerId,
                                upstreamModelId(modelMapper, providerId, fb.model()),
                                0);
                        fallbackMapper.insert(route);
                    }

                    // 3. api-keys → api_keys（哈希做鉴权；另存加密副本供管理台回显）
                    for (String rawKey : api.apiKeys()) {
                        String hash = KeyHasher.sha256Hex(rawKey);
                        ApiKeyDO key = new ApiKeyDO("imported", hash,
                                rawKey.substring(0, Math.min(8, rawKey.length())), modelApi.getId());
                        key.setKeyEncrypted(Crypto.encrypt(rawKey));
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
     * upstreamModel → models 表 id（select-or-create）。null/空 = 透传语义，返回 null。
     * 等于公开模型名的 upstreamModel 同样落库引用——统一"上游模型都有目录条目"的口径。
     * public：管理 API（ModelApiController 整体提交）与种子导入共用同一口径，
     * 目录条目在首次被引用时创建，不要求预先维护。
     */
    public static Long upstreamModelId(ModelMapper modelMapper, Long providerId, String upstreamModel) {
        if (upstreamModel == null || upstreamModel.trim().isEmpty()) {
            return null;
        }
        for (ModelDO m : modelMapper.selectByProvider(providerId)) {
            if (upstreamModel.equals(m.getName())) {
                return m.getId();
            }
        }
        ModelDO created = new ModelDO(providerId, upstreamModel, null, null, null);
        modelMapper.insert(created);
        return created.getId();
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

    /**
     * 从 models 目录表构建单价快照（供应商名 × 上游模型名 → 每百万 token 单价）。
     * 未定价（价格为 null）的条目不入表；非 active 状态同样跳过。
     * 供 {@code ModelPrices.replace} 整体换代——成本估算旁路使用。
     */
    public java.util.Map<String, java.util.List<tech.smartboot.ferry.metrics.ModelPrices.Price>> loadModelPrices() {
        migrateLegacyModelPrices();
        Map<String, java.util.List<tech.smartboot.ferry.metrics.ModelPrices.Price>> prices =
                new LinkedHashMap<String, java.util.List<tech.smartboot.ferry.metrics.ModelPrices.Price>>();
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            ProviderMapper providerMapper = session.getMapper(ProviderMapper.class);
            ModelMapper modelMapper = session.getMapper(ModelMapper.class);
            ModelPriceMapper priceMapper = session.getMapper(ModelPriceMapper.class);
            Map<Long, String> providerNameById = new HashMap<Long, String>();
            for (ModelPriceDO p : priceMapper.selectAll()) {
                if (p.getInputPrice() == null || p.getOutputPrice() == null) {
                    continue; // 输入/输出价缺一 = 该区间未定价
                }
                ModelDO model = modelMapper.selectById(p.getModelId());
                if (model == null || !"active".equals(model.getStatus())) {
                    continue;
                }
                String providerName = providerNameById.get(model.getProviderId());
                if (providerName == null) {
                    ProviderDO provider = providerMapper.selectById(model.getProviderId());
                    if (provider == null) {
                        continue;
                    }
                    providerName = provider.getName();
                    providerNameById.put(model.getProviderId(), providerName);
                }
                String currency = p.getCurrency() == null || p.getCurrency().trim().isEmpty()
                        ? "CNY" : p.getCurrency().trim();
                String key = providerName + PRICE_SEP + model.getName();
                java.util.List<tech.smartboot.ferry.metrics.ModelPrices.Price> versions = prices.get(key);
                if (versions == null) {
                    versions = new ArrayList<tech.smartboot.ferry.metrics.ModelPrices.Price>();
                    prices.put(key, versions);
                }
                versions.add(new tech.smartboot.ferry.metrics.ModelPrices.Price(
                        p.getInputPrice().doubleValue(), p.getOutputPrice().doubleValue(),
                        p.getCacheWritePrice() == null ? null : p.getCacheWritePrice().doubleValue(),
                        p.getCacheReadPrice() == null ? null : p.getCacheReadPrice().doubleValue(),
                        currency,
                        safeMillis(p.getEffectiveFrom(), Long.MIN_VALUE),
                        p.getEffectiveTo() == null ? null : safeMillis(p.getEffectiveTo(), Long.MAX_VALUE)));
            }
            // 保证升序（价格表读取按 model 排序，这里再按 from 全局保证）
            for (java.util.List<tech.smartboot.ferry.metrics.ModelPrices.Price> versions : prices.values()) {
                java.util.Collections.sort(versions, (a, b) -> Long.compare(a.fromMillis, b.fromMillis));
            }
        }
        return prices;
    }

    /**
     * 配置表指纹：七张配置表的行数 + 各行 created_at/updated_at 最大值拼接。
     * 供 {@code ConfigRefresher} 的定时轮询做变更检测（多实例共享 DB 时，
     * 任何实例的写操作都会改变指纹，其余实例据此感知）。api_keys / gateway_instances
     * 不在内——消费者鉴权逐请求查库天然实时，实例纳管数据不参与数据面路由。
     * <p>
     * 查询失败抛 RuntimeException（调用方跳过本轮轮询，下轮重试）。
     */
    public String configFingerprint() {
        // 表名 + 该表可用的变更时间列（子表只有 created_at：整体提交语义下重写子树 = 新行）
        String[][] tables = {
                {"providers", "created_at", "updated_at"},
                {"models", "created_at", "updated_at"},
                {"model_prices", "created_at", null},
                {"model_apis", "created_at", "updated_at"},
                {"api_models", "created_at", "updated_at"},
                {"route_strategies", "created_at", null},
                {"fallback_routes", "created_at", null},
        };
        StringBuilder fingerprint = new StringBuilder();
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            java.sql.Connection connection = session.getConnection();
            for (String[] table : tables) {
                StringBuilder sql = new StringBuilder("SELECT COUNT(*), COALESCE(MAX(")
                        .append(table[1]).append("), '0')");
                if (table[2] != null) {
                    sql.append(", COALESCE(MAX(").append(table[2]).append("), '0')");
                }
                sql.append(" FROM ").append(table[0]);
                fingerprint.append(table[0]).append(':');
                try (java.sql.Statement statement = connection.createStatement();
                     java.sql.ResultSet rs = statement.executeQuery(sql.toString())) {
                    if (rs.next()) {
                        for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                            fingerprint.append(rs.getObject(i)).append('/');
                        }
                    }
                } catch (java.sql.SQLException e) {
                    // 指纹是变更检测的旁路：单表失败让整轮作废（抛出），下轮重试
                    throw new IllegalStateException("配置指纹查询失败: " + table[0], e);
                }
                fingerprint.append('|');
            }
        }
        return fingerprint.toString();
    }

    /**
     * 旧口径一次性迁移：models.input_price 等列（前一版本写入的）转成
     * model_prices 的开放区间行。幂等：model_prices 已有该模型的行即跳过。
     * 迁移后旧列不再读取（保留列本身，便于回滚查看）。
     */
    /** 时间转 millis 的防御封装：极端值（OffsetDateTime.MIN/MAX 一类）落到哨兵，不抛溢出 */
    private static long safeMillis(java.time.OffsetDateTime time, long sentinel) {
        try {
            return time.toInstant().toEpochMilli();
        } catch (ArithmeticException e) {
            return sentinel;
        }
    }

    private void migrateLegacyModelPrices() {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            ModelMapper modelMapper = session.getMapper(ModelMapper.class);
            ModelPriceMapper priceMapper = session.getMapper(ModelPriceMapper.class);
            for (ModelDO m : modelMapper.selectAll()) {
                if (m.getInputPrice() == null || m.getOutputPrice() == null) {
                    continue;
                }
                if (priceMapper.countByModel(m.getId()) > 0) {
                    continue;
                }
                priceMapper.insert(new ModelPriceDO(m.getId(), m.getInputPrice(), m.getOutputPrice(),
                        null, null,
                        m.getCurrency() == null || m.getCurrency().trim().isEmpty() ? "CNY" : m.getCurrency().trim(),
                        // epoch 起点作为"自古生效"的哨兵（OffsetDateTime.MIN 转 millis 会溢出）
                        java.time.OffsetDateTime.ofInstant(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC),
                        null));
            }
        } catch (RuntimeException e) {
            // 迁移失败不阻断启动：估算退化为"未定价"，价格可在管理台重新录入
        }
    }
}

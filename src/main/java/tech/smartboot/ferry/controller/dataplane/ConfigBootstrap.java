/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.dataplane;

import org.apache.ibatis.session.SqlSessionFactory;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.ferry.config.AdminConfig;
import tech.smartboot.ferry.config.ConfigException;
import tech.smartboot.ferry.config.ConfigLoader;
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.config.ModelConfig;
import tech.smartboot.ferry.config.RouteStrategy;
import tech.smartboot.ferry.config.UpstreamConfig;
import tech.smartboot.ferry.metrics.ModelPrices;
import tech.smartboot.ferry.persistence.ConfigBridge;

/**
 * 配置的启动装配：把 {@code FerryConfig}（"config" Bean，order=0）从空快照装载成
 * 可用快照——从 DB 读全部业务配置（{@link ConfigBridge}），空库先从 feat.yaml 的
 * {@code ferry:} 段导入种子，admin 段永远取 feat.yaml（运维凭证不入业务库）。
 * 装载结果只写入 FerryConfig Bean 自身，下游（Forwarder order=50、
 * ProviderRegistry order=100、RouterTable order=120）在各自的 {@code @PostConstruct}
 * 里读到的就是装好的快照。
 * <p>
 * Ferry 只有 DB 一种模式（feat.yaml 的 {@code feat.mybatis} 必配）：业务数据、
 * 消费者密钥、纳管实例全在库，feat.yaml 的 ferry 段是空库首启种子与管理密钥来源。
 * <p>
 * 装载编排放在这个 Bean 而不是 {@code FerryConfig} 里，是为了保住 config 包
 * "纯内存、可裸测"的口径：{@code FerryConfig} 只做快照结构，不反向依赖
 * 持久层——依赖方向保持 persistence → config 单向。运行期的热更新对应物是
 * {@link ConfigRefresher}（order=130，30s 轮询 + CRUD 写后即时触发）。
 * <p>
 * 装载失败抛 {@code ConfigException}，容器启动失败，进程不带着半份配置对外服务。
 * 注意要重抛<b>不带 cause</b> 的副本：FeatException 会把 cause 链拍平到根，
 * 带 cause 的异常经过容器一层就丢了类型与消息（Ferry 的 exit 2 语义依赖这个类型）。
 */
@Bean(value = "configBootstrap", order = 1)
public final class ConfigBootstrap {

    /** 被装载的目标：order=0 创建的空快照，本 Bean 完成装填 */
    @Autowired
    private FerryConfig config;

    /**
     * Feat Cloud 原生 MyBatis 集成生成的 {@code SqlSessionFactory} bean。
     * feat.yaml 配置了 {@code feat.mybatis} 时 AOT 生成该 bean 并注入——
     * 这段是必配项，未配置时容器会在装配阶段报
     * {@code bean[sessionFactory] not ready}（feat 的 @Autowired 无可选注入语义）。
     */
    @Autowired
    private SqlSessionFactory sessionFactory;

    /** 单价快照（成本估算旁路）：启动时从 models 目录装载 */
    @Autowired
    private ModelPrices modelPrices;

    @PostConstruct
    public void init() {
        if (sessionFactory == null) {
            throw new ConfigException("feat.yaml 未配置 feat.mybatis（Ferry 只有 DB 模式）");
        }
        ConfigBridge bridge = new ConfigBridge(sessionFactory);
        // 首次启动 DB 为空时从 feat.yaml 的 ferry 段导入种子
        if (bridge.needsSeed()) {
            bridge.seedFromYaml(ConfigLoader.loadFromFeatYaml());
        }
        // admin 段永远来自 feat.yaml（运维凭证不入业务库）；
        // 段缺省 = 管理面关闭（fail-closed）
        AdminConfig admin = ConfigLoader.loadAdminFromFeatYaml();
        FerryConfig loaded = bridge.loadFromDb(admin);
        config.load(loaded.services(), loaded.modelApis(), loaded.admin());
        // 单价快照（成本估算旁路）：未定价/空目录 = 空表，估算自然跳过
        modelPrices.replace(bridge.loadModelPrices());
        printSummary();
    }

    /**
     * 启动时把"谁会被路由到哪里"直接打出来。
     * 路由错配是这类网关最常见的事故，让它在启动日志里就能被看见。
     * 配置在哪装配，路由表就在哪打印。
     */
    private void printSummary() {
        System.out.println();
        System.out.println("  Ferry 0.1.0  (data plane, feat-cloud " + featVersion() + ")");
        System.out.println("  config   : feat.yaml (DB 模式)");
        System.out.println("  services : " + config.services().size());
        for (UpstreamConfig service : config.services().values()) {
            System.out.println("    " + service.name() + "  " + service.baseUrl());
        }
        System.out.println("  model-apis: " + config.modelApis().size());
        for (ModelApiConfig api : config.modelApis()) {
            System.out.println("    " + api.name() + "  base-path="
                    + (api.basePath().isEmpty() ? "/" : api.basePath()));
            for (ModelConfig model : api.models()) {
                StringBuilder variants = new StringBuilder();
                for (RouteStrategy variant : model.variants()) {
                    if (variants.length() > 0) {
                        variants.append(", ");
                    }
                    variants.append(variant);
                }
                System.out.println("      " + model.name() + "  <- " + variants);
            }
        }
        System.out.println();
    }

    private static String featVersion() {
        String v = tech.smartboot.feat.Feat.VERSION;
        return v == null ? "dev" : v;
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setConfig(FerryConfig config) {
        this.config = config;
    }

    public void setSessionFactory(SqlSessionFactory sessionFactory) {
        this.sessionFactory = sessionFactory;
    }

    public void setModelPrices(ModelPrices modelPrices) {
        this.modelPrices = modelPrices;
    }
}

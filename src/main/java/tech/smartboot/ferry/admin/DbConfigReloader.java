/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.admin;

import org.apache.ibatis.session.SqlSessionFactory;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.ferry.config.AdminConfig;
import tech.smartboot.ferry.config.ConfigLoader;
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.controller.dataplane.RouterTable;
import tech.smartboot.ferry.persistence.ConfigBridge;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * DB 模式的运行时热更新：从数据库重建配置快照并原子替换（连接池换代退役 + 路由表重建，
 * 在途请求持旧引用收尾）。
 * <p>
 * 做成独立 {@code @Bean} 的原因与 {@link RouterTable} 相同：管理端 Controller 实例
 * 不进 Bean 容器、Controller 之间不能互相引用，只能共同依赖本 Bean。
 * YAML 模式没有 DB 可重载（{@code sessionFactory} 为 null 时 {@link #reloadFromDb()}
 * 直接跳过）；YAML 的热更新走 {@code AdminController#reload}（文件 → 快照）。
 * <p>
 * 消费者鉴权不经过这里——{@code ModelApiHandler} 在 DB 模式下逐请求查 api_keys，
 * 密钥的创建/禁用/吊销/过期天然实时生效，无需热更新配合。
 * <p>
 * admin 段每次 reload 都从 ferry.yaml 重新解析（与启动同一路径优先级）——
 * 管理面密钥不属于业务数据，不入库；改 yaml 后调任意 CRUD 触发 reload 即可生效。
 */
@Bean(value = "dbConfigReloader", order = 130)
public final class DbConfigReloader {

    /** DB 模式注入；YAML 模式为 null */
    @Autowired
    private SqlSessionFactory sessionFactory;

    @Autowired
    private ProviderRegistry providerRegistry;

    @Autowired
    private RouterTable routerTable;

    @Autowired
    private FerryConfig config;

    /** 单价快照：单价变更（ModelController PUT）触发 reload 时一并刷新 */
    @Autowired
    private tech.smartboot.ferry.metrics.ModelPrices modelPrices;

    /**
     * 从 DB 重载配置并原子替换运行时快照。
     * <p>
     * synchronized：并发 reload 必须串行，否则"换连接池"与"换路由表"两个动作可能交错成
     * "路由表 A + 连接池 B"的分裂态（与 {@code AdminController#swapRuntime} 同一契约）。
     * 编排顺序：先换连接池（新路由表引用的服务必须先就位），再换路由表。
     */
    public synchronized void reloadFromDb() {
        if (sessionFactory == null) {
            return;
        }
        AdminConfig admin = loadAdmin();
        ConfigBridge bridge = new ConfigBridge(sessionFactory);
        FerryConfig fresh = bridge.loadFromDb(admin);
        providerRegistry.reload(fresh);
        routerTable.applyConfig(fresh);
        // 单价快照换代（成本估算旁路：失败不影响数据面换代结果）
        try {
            modelPrices.replace(bridge.loadModelPrices());
        } catch (RuntimeException e) {
            // 价格表刷新失败只影响估算，保持旧快照继续估算
        }
    }

    /**
     * admin 段从 ferry.yaml 解析（与启动一致的路径优先级）。文件缺失/段缺省 = 关闭，
     * 不让"配置文件被移走"变成"reload 之后管理面裸奔"。
     */
    private AdminConfig loadAdmin() {
        try {
            String path = config.resolvedConfigPath();
            if (path == null || !Files.exists(Paths.get(path))) {
                return new AdminConfig(new java.util.ArrayList<String>());
            }
            return ConfigLoader.loadAdmin(Paths.get(path));
        } catch (RuntimeException e) {
            // admin 段校验失败时保守关闭管理面（fail-closed），数据面照常 reload
            return new AdminConfig(new java.util.ArrayList<String>());
        }
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setSessionFactory(SqlSessionFactory sessionFactory) {
        this.sessionFactory = sessionFactory;
    }

    public void setProviderRegistry(ProviderRegistry providerRegistry) {
        this.providerRegistry = providerRegistry;
    }

    public void setRouterTable(RouterTable routerTable) {
        this.routerTable = routerTable;
    }

    public void setConfig(FerryConfig config) {
        this.config = config;
    }

    public void setModelPrices(tech.smartboot.ferry.metrics.ModelPrices modelPrices) {
        this.modelPrices = modelPrices;
    }
}

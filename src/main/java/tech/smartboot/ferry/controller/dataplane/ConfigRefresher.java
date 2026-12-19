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
import tech.smartboot.feat.cloud.annotation.PreDestroy;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.ferry.config.AdminConfig;
import tech.smartboot.ferry.config.ConfigLoader;
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.persistence.ConfigBridge;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 数据面的配置自取：定时轮询配置源，变更即重建快照并原子替换运行时
 * （连接池换代退役 + 路由表重建，在途请求持旧引用收尾）——不依赖任何外部
 * reload 触发（端点或管理台）。
 * <ul>
 *   <li><b>DB 模式</b>：每 30s 取七张配置表的指纹（行数 + 变更时间戳，
 *       {@link ConfigBridge#configFingerprint}），与上轮不同即重载。多实例共享
 *       同一 DB 时，任何实例的写操作都会让其余实例在下一轮收敛——本网关的
 *       CRUD Controller 写完仍会即时调 {@link #reloadFromDb()}（零延迟反馈），
 *       轮询是兜底收敛通道。</li>
 *   <li><b>YAML 模式</b>：每 30s 看 ferry.yaml 的 mtime + 大小，变了即重读文件。
 *       编辑器保存、rsync 同步、挂载更新（容器重新挂载卷）都覆盖。</li>
 * </ul>
 * 首轮（启动后 10s）只采基线不重载——刚启动装载的就是当前配置；启动到首轮
 * 之间的外部变更会被基线吸收（下一处变更起恢复感知），这是轮询窗口的固有代价。
 * <p>
 * 换代失败保持原快照继续服务、基线不前移（下轮重试）；失败只记日志不抛出——
 * 轮询线程吞异常会静默停摆（ScheduledExecutorService 语义）。
 * <p>
 * 做成独立 {@code @Bean}（order=130）的原因：需要生命周期（{@code @PostConstruct}
 * 起调度线程、{@code @PreDestroy} 收尾），且 CRUD Controller 需要注入它做即时触发。
 * 编排顺序契约：先换连接池（新路由表引用的服务必须先就位），再换路由表。
 * <p>
 * 消费者鉴权不经过这里——{@code ModelApiHandler} 在 DB 模式下逐请求查 api_keys，
 * 密钥的创建/禁用/吊销/过期天然实时生效。
 */
@Bean(value = "configRefresher", order = 130)
public final class ConfigRefresher {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConfigRefresher.class);

    /** 轮询周期：配置新鲜度 vs DB/文件压力的折中 */
    static final long POLL_INTERVAL_SECONDS = 30;
    /** 首轮延迟：让位给启动期的建池/建表/首轮探活 */
    private static final long INITIAL_DELAY_SECONDS = 10;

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

    /** 上轮指纹/文件状态：null = 尚未采过基线（首轮只采不重载） */
    private volatile String lastFingerprint;
    private volatile long lastFileMillis;
    private volatile long lastFileSize;

    private ScheduledExecutorService scheduler;

    @PostConstruct
    public void init() {
        scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            private final AtomicInteger sequence = new AtomicInteger();

            @Override
            public Thread newThread(Runnable task) {
                Thread thread = new Thread(task, "ferry-config-refresh");
                thread.setDaemon(true);
                return thread;
            }
        });
        scheduler.scheduleWithFixedDelay(this::poll, INITIAL_DELAY_SECONDS, POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void destroy() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /**
     * 一轮轮询：按模式检测配置源变更。异常必须就地吞掉（见类注释）。
     */
    void poll() {
        try {
            if (sessionFactory != null) {
                pollDatabase();
            } else {
                pollYamlFile();
            }
        } catch (Throwable e) {
            // 查询失败跳过本轮（基线不动，下轮重试）；换代失败在 reload 内部已保持原快照
            LOGGER.warn("config poll round failed: " + e);
        }
    }

    /**
     * DB 模式：指纹比对。基线未置（首轮）只采样；变化才重载，重载成功后基线前移。
     */
    private void pollDatabase() {
        String fingerprint = new ConfigBridge(sessionFactory).configFingerprint();
        if (lastFingerprint == null) {
            lastFingerprint = fingerprint;
            return;
        }
        if (fingerprint.equals(lastFingerprint)) {
            return;
        }
        reloadFromDb();
        lastFingerprint = fingerprint;
    }

    /**
     * YAML 模式：文件 mtime + 大小比对（mtime 粒度依赖文件系统，双指标降低漏检）。
     */
    private void pollYamlFile() {
        String path = config.resolvedConfigPath();
        java.nio.file.attribute.FileTime mtime;
        long size;
        try {
            java.nio.file.attribute.BasicFileAttributes attrs =
                    Files.readAttributes(Paths.get(path), java.nio.file.attribute.BasicFileAttributes.class);
            mtime = attrs.lastModifiedTime();
            size = attrs.size();
        } catch (java.io.IOException e) {
            // 文件暂时读不到（挂载抖动）：跳过本轮，不动基线
            return;
        }
        if (lastFileMillis == 0) {
            lastFileMillis = mtime.toMillis();
            lastFileSize = size;
            return;
        }
        if (mtime.toMillis() == lastFileMillis && size == lastFileSize) {
            return;
        }
        reloadFromFile(path);
        lastFileMillis = mtime.toMillis();
        lastFileSize = size;
    }

    /**
     * 从 DB 重载配置并原子替换运行时快照（CRUD Controller 的即时触发入口，公开）。
     * <p>
     * synchronized：并发 reload 必须串行，否则"换连接池"与"换路由表"两个动作可能交错成
     * "路由表 A + 连接池 B"的分裂态。编排顺序：先换连接池，再换路由表。
     * admin 段每次都从 ferry.yaml 重新解析（运维凭证不入业务库）。
     */
    public synchronized void reloadFromDb() {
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
     * 从 ferry.yaml 重载（YAML 模式的轮询通道）。快照装载失败抛出——调用方
     * （poll）记日志后保持原快照与旧基线，下轮重试。
     */
    private synchronized void reloadFromFile(String path) {
        FerryConfig fresh = ConfigLoader.loadFile(Paths.get(path));
        providerRegistry.reload(fresh);
        routerTable.applyConfig(fresh);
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

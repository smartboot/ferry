/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.dataplane;

import org.apache.ibatis.session.SqlSessionFactory;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.cloud.annotation.PreDestroy;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.router.Router;
import tech.smartboot.ferry.config.AdminConfig;
import tech.smartboot.ferry.config.ConfigException;
import tech.smartboot.ferry.config.ConfigLoader;
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.config.ModelConfig;
import tech.smartboot.ferry.config.RouteStrategy;
import tech.smartboot.ferry.config.UpstreamConfig;
import tech.smartboot.ferry.persistence.ConfigBridge;
import tech.smartboot.ferry.upstream.UpstreamClientManager;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 数据面配置中心：model-apis / providers 等业务配置的<b>唯一装载者与持有者</b>
 * （原 ConfigBootstrap 启动装配 + ConfigRefresher 热更新，合并至此）。
 * <ul>
 *   <li><b>启动装载</b>（{@code @PostConstruct}，order=1）：空库先从 feat.yaml 的
 *       {@code ferry:} 段导入种子，再从 DB 读全部业务配置（{@link ConfigBridge}）；
 *       admin 段永远取 feat.yaml（运维凭证不入业务库）。装载结果写入 {@code config}
 *       Bean（order=0，UpstreamClientManager order=200 建初始连接池时读它），同时登记为
 *       本类的"当前生效快照"。</li>
 *   <li><b>热更新</b>：每 30s 取六张配置表的指纹（行数 + 变更时间戳，
 *       {@link ConfigBridge#configFingerprint}），与上轮不同即重载；CRUD Controller
 *       写库后调 {@link #reloadFromDb()} 即时触发。多实例共享同一 DB 时，任何实例
 *       的写操作都会让其余实例在下一轮收敛。</li>
 *   <li><b>路由表生成</b>：配置的派生物路由表（{@link Router}）在本类生成与持有——
 *       配置在哪装载，路由表就在哪换。挂点 handler 委托 DataPlaneController 的过程
 *       方法，而 Bean 无法反向引用 Controller（Controller 不进容器），所以工厂由
 *       DataPlaneController 在自己的 {@code @PostConstruct}（order=127，晚于本 Bean）
 *       主动登记（{@link #setRouterFactory}）并触发初始构建
 *       （{@link #rebuildRouter()}，失败上抛 = fail-fast 启动）；此后每次换代在
 *       {@link #reloadFromDb} 内重建，失败保旧表打日志（没有按请求重建，无风暴）。
 *       Controller 每次分发读 {@link #router()}（volatile 原子替换，在途请求持旧表
 *       收尾）。</li>
 * </ul>
 * 换代语义：{@link #reloadFromDb} 先换 UpstreamClientManager 连接池（旧代退役、在途请求
 * 排干收尾），成功后发布新快照、重建路由表、递增代数——读侧看到新代数时连接池、
 * 新快照与新路由表必然已就位（路由表构建失败时例外：旧表继续服务，代数照常递增，
 * 下一轮配置变化恢复尝试）。失败的新配置不碰运行时（异常上抛，调用方按旧快照继续
 * 服务、下轮重试）。
 * <p>
 * Ferry 只有 DB 一种模式（feat.yaml 的 {@code feat.mybatis} 必配）：业务数据、
 * 消费者密钥、纳管实例全在库，feat.yaml 的 ferry 段是空库首启种子与管理密钥来源。
 * <p>
 * 消费者鉴权不经过这里——{@code DataPlaneController} 逐请求查 api_keys，
 * 密钥的创建/禁用/吊销/过期天然实时生效。admin 段不在轮询范围：管理密钥来自构建期
 * 烘入 jar 的 feat.yaml，改密钥 = 重新构建。
 * <p>
 * 装载失败抛 {@code ConfigException}，容器启动失败，进程不带着半份配置对外服务。
 * 注意要重抛<b>不带 cause</b> 的副本：FeatException 会把 cause 链拍平到根，
 * 带 cause 的异常经过容器一层就丢了类型与消息（Ferry 的 exit 2 语义依赖这个类型）。
 */
@Bean(value = "configCenter", order = 1)
public final class ConfigCenter {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConfigCenter.class);

    /** 装配目标：order=0 创建的空快照，本 Bean 在 postConstruct 里完成装填（UpstreamClientManager 读它建初始连接池） */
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

    /** 运行期换代的执行者：连接池整体替换（在途请求排干收尾） */
    @Autowired
    private UpstreamClientManager upstreamClientManager;

    /** 当前生效快照（volatile：reload 后立即对新读者生效；装载前为 null，getter 有守卫） */
    private volatile FerryConfig current;
    /**
     * 当前生效路由表（volatile：换代整体替换，在途请求持旧引用收尾）。
     * 构建由 {@link #routerFactory} 完成；初始构建在 DataPlaneController 的
     * {@code @PostConstruct}（order=127，晚于本 Bean）——本类自己的 init 时工厂
     * 还未登记，不能也不需要构建。
     */
    private volatile Router router;
    /**
     * 路由表工厂（DataPlaneController 登记）：挂点 handler 委托 Controller 的过程
     * 方法，Bean 无法反向引用 Controller，只能由 Controller 主动登记。
     */
    private volatile Function<FerryConfig, Router> routerFactory;
    /** 配置换代计数（reload 成功后递增；诊断值——路由表换代已内化，无需外部对账）。初始 0 = 启动装配的那一代 */
    private volatile long generation;
    /** 当前快照装载时刻（路由表构建时作为 anthropic /v1/models 的 created_at）。 */
    private volatile long loadedAtMillis;
    /** 上轮指纹：启动装载后即取基线（外部变更下一轮就会被看见） */
    private volatile String lastFingerprint;

    private ScheduledExecutorService scheduler;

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
        this.current = loaded;
        this.loadedAtMillis = System.currentTimeMillis();
        this.lastFingerprint = bridge.configFingerprint();
        startScheduler();
        printSummary();
    }

    /**
     * 当前生效的配置快照（reload 换代后立即是新值）。管理面视图、鉴权与路由层
     * 从这里读，不各自持有可变引用。
     */
    public FerryConfig current() {
        FerryConfig snapshot = current;
        if (snapshot == null) {
            throw new IllegalStateException("配置尚未装载（装载由 ConfigCenter 在 order=1 完成）");
        }
        return snapshot;
    }

    /**
     * 当前生效路由表（DataPlaneController 每次分发读它；volatile 原子替换，
     * 换代后新请求立即走新表，在途请求持旧表收尾）。
     */
    public Router router() {
        return router;
    }

    /**
     * 登记路由表工厂（DataPlaneController 在其 {@code @PostConstruct} 调用，
     * 随后立即调 {@link #rebuildRouter()} 完成初始构建）。
     */
    public void setRouterFactory(Function<FerryConfig, Router> routerFactory) {
        this.routerFactory = routerFactory;
    }

    /**
     * 按当前快照重建路由表并原子替换。<b>失败上抛</b>：初始构建（Controller 启动
     * fail-fast）需要它炸出启动失败；换代路径（reloadFromDb）在调用侧 catch 保旧表。
     */
    public void rebuildRouter() {
        this.router = routerFactory.apply(current);
    }

    /**
     * 当前配置代数（reload 成功后递增；初始 0 = 启动装配的那一代）。诊断值——
     * 路由表换代已内化到 reloadFromDb，无外部对账消费方。
     */
    public long generation() {
        return generation;
    }

    /**
     * 当前快照的装载时刻——anthropic /v1/models 的 created_at 以它为准（模型目录
     * 没有创建时间元数据，用"这份目录开始被服务的时间"做诚实值；配置换代即刷新，
     * 路由表重建不刷新）。
     */
    public long loadedAtMillis() {
        return loadedAtMillis;
    }

    /**
     * 从 DB 重载配置并原子替换运行时快照（CRUD Controller 的即时触发入口，公开；
     * 30s 轮询收敛到同一方法）。
     * <p>
     * synchronized：并发 reload 必须串行。编排顺序：先换连接池（UpstreamClientManager.reload，
     * 旧代退役、在途排干），成功后发布新快照、重建路由表、递增代数——读侧看到新代数
     * 时一切已就位。路由表重建失败（如入口路径冲突漏过了落库校验）保旧表继续服务
     * 并打日志：代数照常递增（没有按请求重建的路径，无重试风暴），下一次配置变更
     * 恢复尝试。admin 段每次都从 feat.yaml 重新解析（运维凭证不入业务库；jar 内资源
     * 不可变，实际就是构建期那份——保持与启动同一取值路径，行为一致）。
     */
    public synchronized void reloadFromDb() {
        AdminConfig admin = ConfigLoader.loadAdminFromFeatYaml();
        ConfigBridge bridge = new ConfigBridge(sessionFactory);
        FerryConfig fresh = bridge.loadFromDb(admin);
        upstreamClientManager.reload(fresh);
        this.current = fresh;
        this.loadedAtMillis = System.currentTimeMillis();
        this.generation++;
        try {
            rebuildRouter();
        } catch (Throwable error) {
            // 重建失败保持旧表继续服务；没有按请求重建的路径，无需 failedGeneration 记账
            LOGGER.warn("路由表重建失败（保持旧表）: " + error);
        }
    }

    @PreDestroy
    public void destroy() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ 内部

    private void startScheduler() {
        scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            private final AtomicInteger sequence = new AtomicInteger();

            @Override
            public Thread newThread(Runnable task) {
                Thread thread = new Thread(task, "ferry-config-refresh");
                thread.setDaemon(true);
                return thread;
            }
        });
        // 启动 10s 后开始第一轮（让位给启动期的建池/建表），之后固定延迟轮询
        scheduler.scheduleWithFixedDelay(this::poll, 10, POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /** 轮询周期：配置新鲜度 vs DB 压力的折中 */
    static final long POLL_INTERVAL_SECONDS = 30;

    /**
     * 一轮轮询：DB 指纹比对。异常必须就地吞掉——轮询线程吞异常会静默停摆
     * （ScheduledExecutorService 语义）。查询失败跳过本轮（基线不动，下轮重试）；
     * 换代失败在 {@link #reloadFromDb} 内部已保持原快照，但基线不前移（下轮重试）。
     */
    void poll() {
        try {
            pollDatabase();
        } catch (Throwable e) {
            // 落日志而不上抛
            LOGGER.warn("config poll round failed: " + e);
        }
    }

    /**
     * 指纹比对。变化才重载，重载成功后基线前移。
     */
    private void pollDatabase() {
        String fingerprint = new ConfigBridge(sessionFactory).configFingerprint();
        if (fingerprint.equals(lastFingerprint)) {
            return;
        }
        reloadFromDb();
        lastFingerprint = fingerprint;
    }

    /**
     * 启动时把"谁会被路由到哪里"直接打出来。
     * 路由错配是这类网关最常见的事故，让它在启动日志里就能被看见。
     * 配置在哪装载，路由表就在哪打印。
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

    public void setUpstreamClientManager(UpstreamClientManager upstreamClientManager) {
        this.upstreamClientManager = upstreamClientManager;
    }
}

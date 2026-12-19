/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.config;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.cloud.annotation.Value;
import tech.smartboot.ferry.persistence.ConfigBridge;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.session.SqlSessionFactory;

/**
 * 一份完整配置快照，同时是容器里的装配 Bean（{@code @Bean("config")}）。
 * <p>
 * 铁律：路由层与转发层只读这个对象，
 * 永远不知道它是从文件、etcd 还是控制面来的。快照构建完即不可变，热加载是"整份替换"。
 * <p>
 * 结构对标阿里云 AI 网关：{@code services} 只管连接，{@code model-apis} 是客户端
 * 可见的调用入口（路由 URL + 模型路由），每个模型名可关联多个服务变体。
 * <p>
 * <b>实例化只有一条路</b>：无参构造（feat-cloud-aot 生成代码与 {@link ConfigLoader} 共用），
 * 数据装填分两种——容器装配在 {@code @PostConstruct}（{@link #init()}）里装载，
 * {@link ConfigLoader} 解析完调 {@link #populate(Map, List)}（包内可见）。
 * <p>
 * <b>顺序契约</b>：容器的 {@code @Autowired} 在 postConstruct 之前执行，注入的是"尚未装载"
 * 的引用；数据面（默认 order=127）在它自己的 {@code @PostConstruct} 里读快照，所以本 Bean
 * 的 {@code order=0} 必须小于一切会读配置的 Bean——order 乱了不会静默读空，
 * getter 的未装载守卫会直接抛异常让启动失败。路径优先级：系统属性
 * {@code ferry.config}（测试与运维的运行期入口）&gt; 环境变量 {@code FERRY_CONFIG}
 * &gt; feat.yaml 的 {@code ferry.config}（编译期烘入，默认 {@code conf/ferry.yaml}）。
 * <p>
 * 注解（@Bean / @Value）是 SOURCE 保留策略，不进字节码——core 包在运行期不依赖框架。
 */
@Bean(value = "config", order = 0)
public final class FerryConfig {
    /**
     * feat.yaml 烘进来的默认路径（{@code ferry.config} 缺省时的兜底值即默认约定路径）。
     */
    @Value("${ferry.config:conf/ferry.yaml}")
    private String configPath = "conf/ferry.yaml";

    /**
     * DB 模式判定：Feat Cloud 原生 MyBatis 集成生成的 {@code SqlSessionFactory} bean。
     * feat.yml 未配置 {@code feat.mybatis} 时 AOT 不生成该 bean，注入为 null = YAML 模式。
     * 注意：不要判空后使用——必须通过 {@link #dbMode} 标记，因为 null 可能是注入尚未完成。
     */
    @Autowired
    private SqlSessionFactory sessionFactory;

    /** 单价快照（成本估算旁路）：DB 模式启动时从 models 目录装载 */
    @Autowired
    private tech.smartboot.ferry.metrics.ModelPrices modelPrices;

    private Map<String, UpstreamConfig> services;
    private List<ModelApiConfig> modelApis;
    private AdminConfig admin;
    private boolean dbMode;

    /**
     * 无参构造。feat-cloud-aot 生成代码与 {@link ConfigLoader} 共用；
     * 构造完的对象必须经 {@link #init()} 或 {@link #populate(Map, List)}
     * 装填后才有数据（getter 有未装载守卫）。
     */
    public FerryConfig() {
    }

    /**
     * {@link ConfigLoader} 的装填入口（包内可见）。装填即封口：unmodifiable 包装后不可再变。
     */
    void populate(Map<String, UpstreamConfig> loadedServices, List<ModelApiConfig> loadedModelApis) {
        this.services = Collections.unmodifiableMap(new LinkedHashMap<String, UpstreamConfig>(loadedServices));
        this.modelApis = Collections.unmodifiableList(new ArrayList<ModelApiConfig>(loadedModelApis));
    }

    /**
     * 带 admin 段的装填入口（包内可见）。
     */
    void populate(Map<String, UpstreamConfig> loadedServices, List<ModelApiConfig> loadedModelApis,
                  AdminConfig loadedAdmin) {
        populate(loadedServices, loadedModelApis);
        this.admin = loadedAdmin;
    }

    /**
     * 跨包装填入口（{@code ConfigBridge} 等持久层调用）。
     * 与 {@link #populate(Map, List, AdminConfig)} 等价但 public。
     */
    public void load(Map<String, UpstreamConfig> loadedServices, List<ModelApiConfig> loadedModelApis,
                     AdminConfig loadedAdmin) {
        this.services = Collections.unmodifiableMap(new LinkedHashMap<String, UpstreamConfig>(loadedServices));
        this.modelApis = Collections.unmodifiableList(new ArrayList<ModelApiConfig>(loadedModelApis));
        this.admin = loadedAdmin;
    }

    /**
     * 容器装配的装载钩子。{@code @Value} 已在 loadBean 阶段注入路径，这里完成装载；
     * 装载失败抛 {@code ConfigException}，容器启动失败，进程不带着半份配置对外服务。
     * 注意要重抛<b>不带 cause</b> 的副本：FeatException 会把 cause 链拍平到根，
     * 带 cause 的异常经过容器一层就丢了类型与消息（Ferry 的 exit 2 语义依赖这个类型）。
     */
    @PostConstruct
    public void init() {
        // DB 模式优先：feat.yml 配了 feat.mybatis 时 Feat Cloud 会注入 SqlSessionFactory
        if (sessionFactory != null) {
            dbMode = true;
            ConfigBridge bridge = new ConfigBridge(sessionFactory);
            // 首次启动 DB 为空时从 YAML 导入种子
            if (bridge.needsSeed()) {
                FerryConfig yamlConfig = ConfigLoader.loadFile(Paths.get(resolvePath()));
                bridge.seedFromYaml(yamlConfig);
            }
            // admin 段永远来自 ferry.yaml（运维凭证不入业务库），DB 模式同样生效；
            // 文件缺失/段缺省 = 管理面关闭（fail-closed，与 YAML 模式同语义）
            AdminConfig admin = ConfigLoader.loadAdmin(Paths.get(resolvePath()));
            FerryConfig loaded = bridge.loadFromDb(admin);
            this.services = loaded.services;
            this.modelApis = loaded.modelApis;
            this.admin = loaded.admin;
            // 单价快照（成本估算旁路）：未定价/空目录 = 空表，估算自然跳过
            if (modelPrices != null) {
                modelPrices.replace(bridge.loadModelPrices());
            }
            printSummary("DB 模式");
            return;
        }

        // YAML 模式：读配置文件
        dbMode = false;
        String path = resolvePath();
        FerryConfig loaded;
        try {
            loaded = ConfigLoader.loadFile(Paths.get(path));
        } catch (ConfigException e) {
            throw new ConfigException(e.getMessage());
        }
        this.services = loaded.services;
        this.modelApis = loaded.modelApis;
        this.admin = loaded.admin;
        printSummary(path);
    }

    /**
     * feat-cloud 的 {@code @Value} 注入点（loadBean 阶段由生成代码调用，只存路径，
     * 装载在 {@link #init()}）。手工不要调用。
     */
    public void setConfigPath(String configPath) {
        this.configPath = configPath;
    }

    public void setSessionFactory(SqlSessionFactory sessionFactory) {
        this.sessionFactory = sessionFactory;
    }

    public void setModelPrices(tech.smartboot.ferry.metrics.ModelPrices modelPrices) {
        this.modelPrices = modelPrices;
    }

    public boolean isDbMode() { return dbMode; }

    /**
     * 运行期覆盖通道在前（sysprop / env），feat.yaml 烘入值兜底。
     */
    private String resolvePath() {
        String path = System.getProperty("ferry.config");
        if (path == null || path.trim().isEmpty()) {
            path = System.getenv("FERRY_CONFIG");
        }
        if (path == null || path.trim().isEmpty()) {
            path = configPath;
        }
        return path;
    }

    /**
     * 当前生效的配置文件路径（reload 用同一套优先级解析，保证与启动读的是同一份文件）。
     */
    public String resolvedConfigPath() {
        return resolvePath();
    }

    /**
     * 按配置文件顺序返回。名称 -> 服务。
     */
    public Map<String, UpstreamConfig> services() {
        if (services == null) {
            throw new IllegalStateException("配置尚未装载（容器装配路径靠 setConfigPath 触发装载）");
        }
        return services;
    }

    public UpstreamConfig service(String name) {
        return services().get(name);
    }

    public List<ModelApiConfig> modelApis() {
        if (modelApis == null) {
            throw new IllegalStateException("配置尚未装载（容器装配路径靠 setConfigPath 触发装载）");
        }
        return modelApis;
    }

    /**
     * 管理面配置。未配置 admin 段时返回关闭状态的实例（管理端点整体不可用）。
     */
    public AdminConfig admin() {
        if (admin == null) {
            throw new IllegalStateException("配置尚未装载（容器装配路径靠 setConfigPath 触发装载）");
        }
        return admin;
    }

    /**
     * 启动时把"谁会被路由到哪里"直接打出来。
     * 路由错配是这类网关最常见的事故，让它在启动日志里就能被看见。
     * 配置在哪装配，路由表就在哪打印。
     */
    private void printSummary(String path) {
        System.out.println();
        System.out.println("  Ferry 0.1.0  (data plane, feat-cloud " + featVersion() + ")");
        System.out.println("  config   : " + Paths.get(path).toAbsolutePath());
        System.out.println("  services : " + services.size());
        for (UpstreamConfig service : services.values()) {
            System.out.println("    " + service.name() + "  " + service.baseUrl());
        }
        System.out.println("  model-apis: " + modelApis.size());
        for (ModelApiConfig api : modelApis) {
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
}

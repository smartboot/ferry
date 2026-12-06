package tech.smartboot.ferry.persistence.config;

import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.cloud.annotation.Value;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.ferry.config.ConfigLoader;
import tech.smartboot.ferry.config.FerryConfig;

import java.util.Properties;

/**
 * DB 模式启动钩子。
 * <p>
 * 读取 {@code ferry.db.url} 系统属性（或 feat.yaml 的 {@code ferry.db.url}，
 * 由 Feat Cloud {@code @Value} 注入）。有值时初始化：
 * <ol>
 *   <li>HikariCP 连接池</li>
 *   <li>MyBatis SqlSessionFactory + 全部 Mapper</li>
 *   <li>DB 为空时从 ferry.yaml 导入种子</li>
 *   <li>暴露 {@link #configBridge()} 供 {@code FerryConfig.init()} 等使用</li>
 * </ol>
 * <p>
 * 未配置 {@code ferry.db.url} 时本 Bean 仍创建但 {@link #isEnabled()}=false，
 * FerryConfig 检查后走 YAML 路径（yaml 模式零 DB 依赖）。
 * <p>
 * 装配顺序：order=-1 早于 FerryConfig（order=0），确保 init() 先执行。
 */
@Bean(value = "persistence", order = -1)
public final class PersistenceBean {
    private static final Logger LOGGER = LoggerFactory.getLogger(PersistenceBean.class);

    @Value("${ferry.db.url:}")
    private String dbUrl = "";

    @Value("${ferry.db.username:}")
    private String dbUsername = "";

    @Value("${ferry.db.password:}")
    private String dbPassword = "";

    @Value("${ferry.db.maximum-pool-size:8}")
    private String maximumPoolSizeStr = "8";

    private Persistence persistence;
    private ConfigBridge configBridge;
    private boolean enabled;

    public PersistenceBean() {
    }

    @PostConstruct
    public void init() {
        if (dbUrl == null || dbUrl.trim().isEmpty()) {
            enabled = false;
            LOGGER.info("ferry.db.url 未配置 → YAML 模式（零 DB 依赖）");
            return;
        }
        enabled = true;
        int maximumPoolSize = 8;
        try {
            if (maximumPoolSizeStr != null && !maximumPoolSizeStr.trim().isEmpty()) {
                maximumPoolSize = Integer.parseInt(maximumPoolSizeStr.trim());
            }
        } catch (NumberFormatException ignored) {
            LOGGER.warn("ferry.db.maximum-pool-size 解析失败，使用默认值 8: " + maximumPoolSizeStr);
        }

        Properties props = new Properties();
        props.setProperty("url", dbUrl);
        if (dbUsername != null && !dbUsername.isEmpty()) props.setProperty("username", dbUsername);
        if (dbPassword != null && !dbPassword.isEmpty()) props.setProperty("password", dbPassword);
        props.setProperty("maximum-pool-size", String.valueOf(maximumPoolSize));

        Persistence.DbSettings settings = Persistence.DbSettings.fromProperties(props);
        this.persistence = new Persistence(settings);
        this.configBridge = new ConfigBridge(persistence.sqlSessionFactory());

        // 首次启动：DB 为空时导入种子
        if (configBridge.needsSeed()) {
            LOGGER.info("DB 为空，从 ferry.yaml 导入种子...");
            FerryConfig yamlConfig = ConfigLoader.loadFile(java.nio.file.Paths.get("conf/ferry.yaml"));
            int imported = configBridge.seedFromYaml(yamlConfig);
            LOGGER.info("种子导入完成: " + imported + " 条");
        } else {
            LOGGER.info("DB 已有数据，跳过种子导入");
        }
    }

    public boolean isEnabled() { return enabled; }
    public Persistence persistence() { return persistence; }
    public ConfigBridge configBridge() { return configBridge; }

    public void setDbUrl(String dbUrl) { this.dbUrl = dbUrl; }
    public void setDbUsername(String dbUsername) { this.dbUsername = dbUsername; }
    public void setDbPassword(String dbPassword) { this.dbPassword = dbPassword; }
    public void setMaximumPoolSizeStr(String maximumPoolSizeStr) { this.maximumPoolSizeStr = maximumPoolSizeStr; }
}

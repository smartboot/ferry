/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.persistence.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;

import javax.sql.DataSource;
import java.util.Properties;

/**
 * DB 模式的 MyBatis 装配（yaml 模式不初始化）。
 * <p>
 * Feat Cloud 不是 Spring——SqlSessionFactory 手工构建：
 * HikariCP 连接池 → MyBatis Environment → Configuration（注册 Mapper）→ SqlSessionFactory。
 * <p>
 * 数据源参数来自 ferry.yaml 的 {@code ferry.db} 段：
 * <pre>
 * ferry:
 *   db:
 *     url: jdbc:postgresql://localhost:5432/ferry
 *     username: ferry
 *     password: ferry
 *     maximum-pool-size: 8
 * </pre>
 * 该段不出现或 url 为空时，{@link #enabled()} 返回 false，调用方跳过整个持久层。
 */
public final class Persistence {
    private static final Logger LOGGER = LoggerFactory.getLogger(Persistence.class);

    private static final int DEFAULT_POOL_SIZE = 8;
    private static final int MIN_IDLE = 2;
    private static final long CONNECTION_TIMEOUT_MS = 5000;

    private final SqlSessionFactory sqlSessionFactory;
    private final HikariDataSource dataSource;

    public Persistence(DbSettings settings) {
        this.dataSource = buildDataSource(settings);
        this.sqlSessionFactory = buildSqlSessionFactory(dataSource);
        MapperRegistration.registerAll(this.sqlSessionFactory);
        LOGGER.info("DB 模式初始化完成: " + settings.url);
    }

    /**
     * DB 模式是否启用：db 配置段存在且 url 非空。
     */
    public static boolean enabled(DbSettings settings) {
        return settings != null && settings.url != null && !settings.url.trim().isEmpty();
    }

    public SqlSessionFactory sqlSessionFactory() {
        return sqlSessionFactory;
    }

    public String dataSourceUrl() {
        return dataSource.getJdbcUrl();
    }

    public DataSource dataSource() {
        return dataSource;
    }

    /**
     * 优雅关闭：排干连接池。
     */
    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
            LOGGER.info("DB 连接池已关闭");
        }
    }

    private static HikariDataSource buildDataSource(DbSettings settings) {
        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(settings.url);
        hikari.setUsername(settings.username);
        hikari.setPassword(settings.password);
        hikari.setMaximumPoolSize(settings.maximumPoolSize > 0 ? settings.maximumPoolSize : DEFAULT_POOL_SIZE);
        hikari.setMinimumIdle(MIN_IDLE);
        hikari.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
        hikari.setPoolName("ferry-db");
        // PostgreSQL 驱动推荐：禁用语句缓存干扰
        hikari.addDataSourceProperty("prepareThreshold", "0");
        HikariDataSource ds = new HikariDataSource(hikari);
        // 连接失败在构造期就抛出——模式判定不静默回退（fail-fast，见 phase-1-backend.md §8）
        try (java.sql.Connection conn = ds.getConnection()) {
            if (conn == null) {
                throw new IllegalStateException("无法建立数据库连接: " + settings.url);
            }
        } catch (java.sql.SQLException e) {
            ds.close();
            throw new IllegalStateException("数据库连接失败: " + settings.url + " —— " + e.getMessage(), e);
        }
        return ds;
    }

    private static SqlSessionFactory buildSqlSessionFactory(DataSource dataSource) {
        Environment environment = new Environment("ferry", new JdbcTransactionFactory(), dataSource);
        Configuration configuration = new Configuration(environment);
        // Mapper 注册由 PersistenceBeans 调用 registerMappers() 完成（保持本类无业务耦合）
        configuration.setMapUnderscoreToCamelCase(true);
        return new SqlSessionFactoryBuilder().build(configuration);
    }

    /**
     * DB 模式配置段（来自 ferry.yaml 的 ferry.db）。
     */
    public static final class DbSettings {
        private String url;
        private String username;
        private String password;
        private int maximumPoolSize;

        public static DbSettings fromProperties(Properties props) {
            if (props == null) {
                return null;
            }
            DbSettings settings = new DbSettings();
            settings.url = props.getProperty("url");
            settings.username = props.getProperty("username");
            settings.password = props.getProperty("password");
            String poolSize = props.getProperty("maximum-pool-size");
            if (poolSize != null && !poolSize.trim().isEmpty()) {
                settings.maximumPoolSize = Integer.parseInt(poolSize.trim());
            }
            return settings;
        }

        public String url() { return url; }
        public String username() { return username; }
        public String password() { return password; }
        public int maximumPoolSize() { return maximumPoolSize; }
    }
}

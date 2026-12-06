package tech.smartboot.ferry.persistence.config;

import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.binding.MapperRegistry;
import org.apache.ibatis.session.Configuration;
import tech.smartboot.ferry.persistence.mapper.*;

/**
 * 注册所有 Mapper 接口到 MyBatis 的 Configuration。
 * Feat Cloud 不是 Spring——没有 mybatis-spring 扫描机制，
 * 所以这里手工把每个 @Mapper 接口注册到 SqlSessionFactory 的 Configuration。
 * <p>
 * 添加新 Mapper 时：
 * 1. 在 persistence.mapper 包创建 @Mapper 接口
 * 2. 在这里的 registerAll() 里加一行
 */
public final class MapperRegistration {
    private MapperRegistration() {}

    public static void registerAll(SqlSessionFactory sqlSessionFactory) {
        Configuration configuration = sqlSessionFactory.getConfiguration();
        MapperRegistry registry = configuration.getMapperRegistry();
        registry.addMapper(ProviderMapper.class);
        registry.addMapper(ModelMapper.class);
        registry.addMapper(ModelApiMapper.class);
        registry.addMapper(ApiModelMapper.class);
        registry.addMapper(RouteStrategyMapper.class);
        registry.addMapper(FallbackRouteMapper.class);
        registry.addMapper(ApiKeyMapper.class);
    }
}

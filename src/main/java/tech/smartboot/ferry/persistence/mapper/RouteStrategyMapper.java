package tech.smartboot.ferry.persistence.mapper;

import org.apache.ibatis.annotations.*;
import tech.smartboot.ferry.persistence.entity.RouteStrategyDO;

import java.util.List;

@Mapper
public interface RouteStrategyMapper {

    String COLS = "rs.id, rs.api_model_id, rs.provider_id, rs.model_id, rs.weight, rs.position, rs.created_at, " +
            "p.name AS provider_name, m.name AS model_name";

    @Insert("INSERT INTO route_strategies (api_model_id, provider_id, model_id, weight, position) " +
            "VALUES (#{apiModelId}, #{providerId}, #{modelId}, #{weight}, #{position})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(RouteStrategyDO route);

    @Select("SELECT " + COLS + " FROM route_strategies rs " +
            "LEFT JOIN providers p ON p.id = rs.provider_id " +
            "LEFT JOIN models m ON m.id = rs.model_id " +
            "WHERE rs.id = #{id}")
    RouteStrategyDO selectById(@Param("id") Long id);

    @Select("SELECT " + COLS + " FROM route_strategies rs " +
            "LEFT JOIN providers p ON p.id = rs.provider_id " +
            "LEFT JOIN models m ON m.id = rs.model_id " +
            "WHERE rs.api_model_id = #{apiModelId} ORDER BY rs.position, rs.id")
    List<RouteStrategyDO> selectByApiModel(@Param("apiModelId") Long apiModelId);

    @Select("SELECT " + COLS + " FROM route_strategies rs " +
            "LEFT JOIN providers p ON p.id = rs.provider_id " +
            "LEFT JOIN models m ON m.id = rs.model_id " +
            "ORDER BY rs.api_model_id, rs.position, rs.id")
    List<RouteStrategyDO> selectAll();

    @Delete("DELETE FROM route_strategies WHERE api_model_id = #{apiModelId}")
    int deleteByApiModel(@Param("apiModelId") Long apiModelId);

    @Delete("DELETE FROM route_strategies WHERE id = #{id}")
    int deleteById(@Param("id") Long id);
}

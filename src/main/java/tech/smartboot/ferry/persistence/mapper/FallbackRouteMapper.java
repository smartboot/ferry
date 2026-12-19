package tech.smartboot.ferry.persistence.mapper;

import org.apache.ibatis.annotations.*;
import tech.smartboot.ferry.persistence.entity.FallbackRouteDO;

import java.util.List;

@Mapper
public interface FallbackRouteMapper {

    String COLS = "fr.id, fr.api_id, fr.provider_id, fr.model_id, fr.position, fr.created_at, " +
            "p.name AS provider_name, m.name AS model_name";

    @Insert("INSERT INTO fallback_routes (api_id, provider_id, model_id, position) " +
            "VALUES (#{apiId}, #{providerId}, #{modelId}, #{position})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(FallbackRouteDO route);

    @Select("SELECT " + COLS + " FROM fallback_routes fr " +
            "LEFT JOIN providers p ON p.id = fr.provider_id " +
            "LEFT JOIN models m ON m.id = fr.model_id " +
            "WHERE fr.api_id = #{apiId} ORDER BY fr.position, fr.id")
    List<FallbackRouteDO> selectByApi(@Param("apiId") Long apiId);

    @Select("SELECT " + COLS + " FROM fallback_routes fr " +
            "LEFT JOIN providers p ON p.id = fr.provider_id " +
            "LEFT JOIN models m ON m.id = fr.model_id " +
            "ORDER BY fr.api_id, fr.position, fr.id")
    List<FallbackRouteDO> selectAll();

    @Delete("DELETE FROM fallback_routes WHERE api_id = #{apiId}")
    int deleteByApi(@Param("apiId") Long apiId);

    @Delete("DELETE FROM fallback_routes WHERE id = #{id}")
    int deleteById(@Param("id") Long id);
}

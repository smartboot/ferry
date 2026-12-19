package tech.smartboot.ferry.persistence.mapper;

import org.apache.ibatis.annotations.*;
import tech.smartboot.ferry.persistence.entity.ApiModelDO;

import java.util.List;

@Mapper
public interface ApiModelMapper {

    String COLS = "id, api_id, public_name, description, status, position, created_at, updated_at";

    @Insert("INSERT INTO api_models (api_id, public_name, description, status, position) " +
            "VALUES (#{apiId}, #{publicName}, #{description}, #{status}, #{position})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(ApiModelDO model);

    @Select("SELECT " + COLS + " FROM api_models WHERE id = #{id}")
    ApiModelDO selectById(@Param("id") Long id);

    @Select("SELECT " + COLS + " FROM api_models WHERE api_id = #{apiId} ORDER BY position, id")
    List<ApiModelDO> selectByApi(@Param("apiId") Long apiId);

    @Select("SELECT " + COLS + " FROM api_models ORDER BY api_id, position, id")
    List<ApiModelDO> selectAll();

    @Update("UPDATE api_models SET public_name = #{publicName}, description = #{description}, " +
            "status = #{status}, position = #{position}, updated_at = now() WHERE id = #{id}")
    int update(ApiModelDO model);

    @Delete("DELETE FROM api_models WHERE api_id = #{apiId}")
    int deleteByApi(@Param("apiId") Long apiId);

    @Delete("DELETE FROM api_models WHERE id = #{id}")
    int deleteById(@Param("id") Long id);
}

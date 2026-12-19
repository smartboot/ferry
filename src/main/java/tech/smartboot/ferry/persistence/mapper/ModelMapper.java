package tech.smartboot.ferry.persistence.mapper;

import org.apache.ibatis.annotations.*;
import tech.smartboot.ferry.persistence.entity.ModelDO;

import java.util.List;

@Mapper
public interface ModelMapper {

    String COLS = "id, provider_id, name, display_name, model_type, context_length, "
            + "input_price, output_price, currency, status, created_at, updated_at";

    @Insert("INSERT INTO models (provider_id, name, display_name, model_type, context_length, status) " +
            "VALUES (#{providerId}, #{name}, #{displayName}, #{modelType}, #{contextLength}, #{status})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(ModelDO model);

    @Select("SELECT " + COLS + " FROM models WHERE id = #{id}")
    ModelDO selectById(@Param("id") Long id);

    @Select("SELECT " + COLS + " FROM models WHERE provider_id = #{providerId} ORDER BY name")
    List<ModelDO> selectByProvider(@Param("providerId") Long providerId);

    @Select("SELECT " + COLS + " FROM models ORDER BY provider_id, name")
    List<ModelDO> selectAll();

    @Select("SELECT " + COLS + " FROM models WHERE status = 'active' ORDER BY provider_id, name")
    List<ModelDO> selectActive();

    @Update("UPDATE models SET provider_id = #{providerId}, name = #{name}, display_name = #{displayName}, " +
            "model_type = #{modelType}, context_length = #{contextLength}, input_price = #{inputPrice}, " +
            "output_price = #{outputPrice}, currency = #{currency}, status = #{status}, " +
            "updated_at = now() WHERE id = #{id}")
    int update(ModelDO model);

    @Delete("DELETE FROM models WHERE id = #{id}")
    int deleteById(@Param("id") Long id);

    @Select("SELECT COUNT(*) FROM models")
    int count();

    @Select("SELECT COUNT(*) FROM route_strategies WHERE model_id = #{id}")
    int countReferences(@Param("id") Long id);
}

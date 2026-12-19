package tech.smartboot.ferry.persistence.mapper;

import org.apache.ibatis.annotations.*;
import tech.smartboot.ferry.persistence.entity.ModelApiDO;

import java.util.List;

@Mapper
public interface ModelApiMapper {

    String COLS = "id, name, protocol, base_path, auth_enabled, description, status, created_at, updated_at";

    @Insert("INSERT INTO model_apis (name, protocol, base_path, auth_enabled, description, status) " +
            "VALUES (#{name}, #{protocol}, #{basePath}, #{authEnabled}, #{description}, #{status})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(ModelApiDO api);

    @Select("SELECT " + COLS + " FROM model_apis WHERE id = #{id}")
    ModelApiDO selectById(@Param("id") Long id);

    @Select("SELECT " + COLS + " FROM model_apis WHERE name = #{name}")
    ModelApiDO selectByName(@Param("name") String name);

    @Select("SELECT " + COLS + " FROM model_apis ORDER BY id")
    List<ModelApiDO> selectAll();

    @Update("UPDATE model_apis SET name = #{name}, protocol = #{protocol}, base_path = #{basePath}, " +
            "auth_enabled = #{authEnabled}, description = #{description}, status = #{status}, " +
            "updated_at = now() WHERE id = #{id}")
    int update(ModelApiDO api);

    @Update("UPDATE model_apis SET status = #{status}, updated_at = now() WHERE id = #{id}")
    int updateStatus(@Param("id") Long id, @Param("status") String status);

    @Delete("DELETE FROM model_apis WHERE id = #{id}")
    int deleteById(@Param("id") Long id);

    @Select("SELECT COUNT(*) FROM model_apis")
    int count();
}

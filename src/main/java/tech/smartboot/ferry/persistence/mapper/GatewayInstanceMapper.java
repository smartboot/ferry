package tech.smartboot.ferry.persistence.mapper;

import org.apache.ibatis.annotations.*;
import tech.smartboot.ferry.persistence.entity.GatewayInstance;

import java.util.List;

/**
 * gateway_instances CRUD + 探测结果回写。
 * <p>
 * 探测列（last_probe_at / last_probe_ok / last_probe_error / remote_status）
 * 只有 {@code updateProbe} 一个写入口——CRUD 与探测互不覆盖。
 */
@Mapper
public interface GatewayInstanceMapper {

    String COLS = "id, name, base_url, admin_key_encrypted, environment, description, status, "
            + "last_probe_at, last_probe_ok, last_probe_error, remote_status, created_at, updated_at";

    @Insert("INSERT INTO gateway_instances (name, base_url, admin_key_encrypted, environment, description, status) "
            + "VALUES (#{name}, #{baseUrl}, #{adminKeyEncrypted}, #{environment}, #{description}, #{status})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(GatewayInstance instance);

    @Select("SELECT " + COLS + " FROM gateway_instances WHERE id = #{id}")
    GatewayInstance selectById(@Param("id") Long id);

    @Select("SELECT " + COLS + " FROM gateway_instances WHERE name = #{name}")
    GatewayInstance selectByName(@Param("name") String name);

    @Select("SELECT " + COLS + " FROM gateway_instances ORDER BY id")
    List<GatewayInstance> selectAll();

    @Select("SELECT " + COLS + " FROM gateway_instances WHERE status = 'active' ORDER BY id")
    List<GatewayInstance> selectActive();

    @Update("UPDATE gateway_instances SET name = #{name}, base_url = #{baseUrl}, "
            + "admin_key_encrypted = COALESCE(#{adminKeyEncrypted}, admin_key_encrypted), "
            + "environment = #{environment}, description = #{description}, updated_at = now() WHERE id = #{id}")
    int update(GatewayInstance instance);

    @Update("UPDATE gateway_instances SET status = #{status}, updated_at = now() WHERE id = #{id}")
    int updateStatus(@Param("id") Long id, @Param("status") String status);

    @Update("UPDATE gateway_instances SET last_probe_at = #{lastProbeAt}, last_probe_ok = #{lastProbeOk}, "
            + "last_probe_error = #{lastProbeError}, remote_status = #{remoteStatus} WHERE id = #{id}")
    int updateProbe(GatewayInstance instance);

    @Delete("DELETE FROM gateway_instances WHERE id = #{id}")
    int deleteById(@Param("id") Long id);

    @Select("SELECT COUNT(*) FROM gateway_instances")
    int count();
}

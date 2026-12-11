package tech.smartboot.ferry.persistence.mapper;

import org.apache.ibatis.annotations.*;
import tech.smartboot.ferry.persistence.entity.Provider;

import java.util.List;

@Mapper
public interface ProviderMapper {

    String COLS = "id, name, protocol, base_url, api_key_encrypted, timeout_ms, max_concurrency, status, description, vendor, created_at, updated_at";

    @Insert("INSERT INTO providers (name, protocol, base_url, api_key_encrypted, timeout_ms, max_concurrency, status, description, vendor) " +
            "VALUES (#{name}, #{protocol}, #{baseUrl}, #{apiKeyEncrypted}, #{timeoutMs}, #{maxConcurrency}, #{status}, #{description}, #{vendor})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(Provider provider);

    @Select("SELECT " + COLS + " FROM providers WHERE id = #{id}")
    Provider selectById(@Param("id") Long id);

    @Select("SELECT " + COLS + " FROM providers WHERE name = #{name}")
    Provider selectByName(@Param("name") String name);

    @Select("SELECT " + COLS + " FROM providers ORDER BY id")
    List<Provider> selectAll();

    @Select("SELECT " + COLS + " FROM providers WHERE status = 'active' ORDER BY id")
    List<Provider> selectActive();

    @Update("UPDATE providers SET name = #{name}, protocol = #{protocol}, base_url = #{baseUrl}, " +
            "api_key_encrypted = COALESCE(#{apiKeyEncrypted}, api_key_encrypted), " +
            "timeout_ms = #{timeoutMs}, max_concurrency = #{maxConcurrency}, status = #{status}, " +
            "description = #{description}, vendor = #{vendor}, updated_at = now() WHERE id = #{id}")
    int update(Provider provider);

    @Update("UPDATE providers SET status = #{status}, updated_at = now() WHERE id = #{id}")
    int updateStatus(@Param("id") Long id, @Param("status") String status);

    @Delete("DELETE FROM providers WHERE id = #{id}")
    int deleteById(@Param("id") Long id);

    @Select("SELECT COUNT(*) FROM providers")
    int count();

    /**
     * 判断该 provider 是否被 route_strategies 或 fallback_routes 引用（删除前检查）。
     */
    @Select("SELECT (SELECT COUNT(*) FROM route_strategies WHERE provider_id = #{id}) + " +
            "(SELECT COUNT(*) FROM fallback_routes WHERE provider_id = #{id})")
    int countReferences(@Param("id") Long id);
}

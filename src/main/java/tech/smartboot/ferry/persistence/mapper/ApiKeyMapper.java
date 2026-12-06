package tech.smartboot.ferry.persistence.mapper;

import org.apache.ibatis.annotations.*;
import tech.smartboot.ferry.persistence.entity.ApiKey;

import java.util.List;

@Mapper
public interface ApiKeyMapper {

    String COLS = "id, name, key_hash, key_prefix, api_id, status, last_used_at, created_by, created_at, expires_at";

    @Insert("INSERT INTO api_keys (name, key_hash, key_prefix, api_id, status, created_by, expires_at) " +
            "VALUES (#{name}, #{keyHash}, #{keyPrefix}, #{apiId}, #{status}, #{createdBy}, #{expiresAt})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(ApiKey key);

    @Select("SELECT " + COLS + " FROM api_keys WHERE id = #{id}")
    ApiKey selectById(@Param("id") Long id);

    /**
     * 鉴权路径：按 hash 精确查找（status = active 才算有效）。
     */
    @Select("SELECT " + COLS + " FROM api_keys WHERE key_hash = #{keyHash} AND status = 'active' LIMIT 1")
    ApiKey selectActiveByHash(@Param("keyHash") String keyHash);

    @Select("SELECT " + COLS + " FROM api_keys WHERE api_id = #{apiId} ORDER BY created_at DESC")
    List<ApiKey> selectByApi(@Param("apiId") Long apiId);

    @Select("SELECT " + COLS + " FROM api_keys ORDER BY created_at DESC")
    List<ApiKey> selectAll();

    @Update("UPDATE api_keys SET status = #{status} WHERE id = #{id}")
    int updateStatus(@Param("id") Long id, @Param("status") String status);

    @Update("UPDATE api_keys SET last_used_at = now() WHERE id = #{id}")
    int touchLastUsed(@Param("id") Long id);

    @Delete("DELETE FROM api_keys WHERE id = #{id}")
    int deleteById(@Param("id") Long id);

    @Select("SELECT COUNT(*) FROM api_keys WHERE api_id = #{apiId} AND status = 'active'")
    int countActiveByApi(@Param("apiId") Long apiId);

    /**
     * 数据面鉴权用的轻量查询：某 api 下所有 active key 的 hash。
     */
    @Select("SELECT key_hash FROM api_keys WHERE api_id = #{apiId} AND status = 'active'")
    List<String> selectActiveHashesByApi(@Param("apiId") Long apiId);
}

package tech.smartboot.ferry.persistence.mapper;

import org.apache.ibatis.annotations.*;
import tech.smartboot.ferry.persistence.entity.ApiKeyDO;

import java.util.List;

@Mapper
public interface ApiKeyMapper {

    String COLS = "id, name, key_hash, key_prefix, key_encrypted, api_id, status, last_used_at, created_by, created_at, expires_at";

    /**
     * 列表过滤条件的公共片段（分页查询与计数共用）：
     * <ul>
     *   <li>apiId：授权口径与鉴权一致（api_id 主授权 ∪ grants 多选，EXISTS 走
     *       api_key_grants(api_key_id, api_id) 唯一索引——不要改写回
     *       {@code id IN (SELECT ... UNION SELECT ...)}，H2 对 UNION 子查询的
     *       执行计划是逐行相关求值，2 万数据量下分钟级）</li>
     *   <li>excludeApiId：排除对该入口具备任意授权的 key（"可添加的消费者"候选）</li>
     *   <li>status / name：精确状态、模糊名称</li>
     * </ul>
     */
    String FILTER = "<where>"
            + "<if test='apiId != null'>"
            + " AND (EXISTS (SELECT 1 FROM api_key_grants g WHERE g.api_key_id = api_keys.id AND g.api_id = #{apiId})"
            + " OR api_id = #{apiId})"
            + "</if>"
            + "<if test='excludeApiId != null'>"
            + " AND NOT EXISTS (SELECT 1 FROM api_key_grants g WHERE g.api_key_id = api_keys.id AND g.api_id = #{excludeApiId})"
            + " AND (api_id IS NULL OR api_id != #{excludeApiId})"
            + "</if>"
            + "<if test='status != null and status != \"\"'> AND status = #{status}</if>"
            + "<if test='name != null and name != \"\"'> AND name LIKE '%' || #{name} || '%'</if>"
            + "</where>";

    @Insert("INSERT INTO api_keys (name, key_hash, key_prefix, key_encrypted, api_id, status, created_by, expires_at) " +
            "VALUES (#{name}, #{keyHash}, #{keyPrefix}, #{keyEncrypted}, #{apiId}, #{status}, #{createdBy}, #{expiresAt})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(ApiKeyDO key);

    @Select("SELECT " + COLS + " FROM api_keys WHERE id = #{id}")
    ApiKeyDO selectById(@Param("id") Long id);

    /**
     * 鉴权路径：按 hash 精确查找（status = active 才算有效）。
     */
    @Select("SELECT " + COLS + " FROM api_keys WHERE key_hash = #{keyHash} AND status = 'active' LIMIT 1")
    ApiKeyDO selectActiveByHash(@Param("keyHash") String keyHash);

    /** 分页列表（created_at DESC, id DESC 保证批量导入的同秒记录稳定有序） */
    @Select("<script>SELECT " + COLS + " FROM api_keys" + FILTER
            + " ORDER BY created_at DESC, id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<ApiKeyDO> selectPage(@Param("apiId") Long apiId, @Param("excludeApiId") Long excludeApiId,
                             @Param("status") String status, @Param("name") String name,
                             @Param("offset") int offset, @Param("limit") int limit);

    /** 与 selectPage 同口径的总数 */
    @Select("<script>SELECT COUNT(*) FROM api_keys" + FILTER + "</script>")
    long countKeys(@Param("apiId") Long apiId, @Param("excludeApiId") Long excludeApiId,
                   @Param("status") String status, @Param("name") String name);

    @Update("UPDATE api_keys SET status = #{status} WHERE id = #{id}")
    int updateStatus(@Param("id") Long id, @Param("status") String status);

    /** 整体替换授权时同步主授权列（api_id 与授权表是 UNION 关系，需一起换） */
    @Update("UPDATE api_keys SET api_id = #{apiId} WHERE id = #{id}")
    int updateApiId(@Param("id") Long id, @Param("apiId") Long apiId);

    /**
     * 刷新最近使用时间（条件写：距上次刷新不足 threshold 才落库——
     * 管理页展示是分钟级精度，不值得每请求一条 UPDATE 占 H2 写锁）。
     */
    @Update("UPDATE api_keys SET last_used_at = now() WHERE id = #{id}"
            + " AND (last_used_at IS NULL OR last_used_at < #{threshold})")
    int touchLastUsed(@Param("id") Long id, @Param("threshold") java.time.OffsetDateTime threshold);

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

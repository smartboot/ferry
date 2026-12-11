package tech.smartboot.ferry.persistence.mapper;

import org.apache.ibatis.annotations.*;
import tech.smartboot.ferry.persistence.entity.ApiKeyGrant;

import java.util.List;

/**
 * 消费者授权关系（api_key_grants）：整体替换语义（先删后插），与 ModelApiController 一致。
 * 鉴权路径按 hash 查（selectGrantedApiIdsByHash）：数据面逐请求调用，保持轻量。
 */
@Mapper
public interface ApiKeyGrantMapper {

    String COLS = "id, api_key_id, api_id, created_at";

    @Insert("INSERT INTO api_key_grants (api_key_id, api_id) VALUES (#{apiKeyId}, #{apiId})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(ApiKeyGrant grant);

    /** 某把 key 的全部授权（含 api 名称，管理页展示用） */
    @Select("SELECT g.id, g.api_key_id, g.api_id, g.created_at, a.name AS api_name, a.base_path AS base_path " +
            "FROM api_key_grants g LEFT JOIN model_apis a ON g.api_id = a.id " +
            "WHERE g.api_key_id = #{apiKeyId} ORDER BY g.id")
    List<ApiKeyGrant> selectByApiKey(@Param("apiKeyId") Long apiKeyId);

    /** 授权给某个 Model API 的 key（含 key 名称，API 详情侧展示用） */
    @Select("SELECT g.id, g.api_key_id, g.api_id, g.created_at, k.name AS key_name " +
            "FROM api_key_grants g LEFT JOIN api_keys k ON g.api_key_id = k.id " +
            "WHERE g.api_id = #{apiId} ORDER BY g.id")
    List<ApiKeyGrant> selectByApi(@Param("apiId") Long apiId);

    /**
     * 鉴权路径：某凭证 hash 被授权访问的 Model API <b>名称</b>集合（数据面逐请求调用）。
     * 两路 UNION：新授权表 + 旧 api_keys.api_id 单选列（向后兼容，未迁移的老 key 仍生效）。
     * 只查名称（入口匹配靠唯一名，配置快照不持有 DB id），单条索引查询。
     */
    @Select("SELECT a.name FROM api_keys k JOIN model_apis a ON k.api_id = a.id " +
            "WHERE k.key_hash = #{keyHash} AND k.status = 'active' " +
            "UNION " +
            "SELECT a.name FROM api_key_grants g JOIN api_keys k ON g.api_key_id = k.id " +
            "JOIN model_apis a ON g.api_id = a.id " +
            "WHERE k.key_hash = #{keyHash} AND k.status = 'active'")
    List<String> selectGrantedApiNamesByHash(@Param("keyHash") String keyHash);

    /** 整体替换：删除某把 key 的全部授权 */
    @Delete("DELETE FROM api_key_grants WHERE api_key_id = #{apiKeyId}")
    int deleteByApiKey(@Param("apiKeyId") Long apiKeyId);

    /** 单条解除授权 */
    @Delete("DELETE FROM api_key_grants WHERE api_key_id = #{apiKeyId} AND api_id = #{apiId}")
    int deleteOne(@Param("apiKeyId") Long apiKeyId, @Param("apiId") Long apiId);

    /** 某个 Model API 删除时 CASCADE 兜底（显式删除便于事务内编排） */
    @Delete("DELETE FROM api_key_grants WHERE api_id = #{apiId}")
    int deleteByApi(@Param("apiId") Long apiId);
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.dataplane;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.persistence.entity.ApiKeyDO;
import tech.smartboot.ferry.persistence.mapper.ApiKeyGrantMapper;
import tech.smartboot.ferry.persistence.mapper.ApiKeyMapper;
import tech.smartboot.ferry.protocol.Responder;
import tech.smartboot.ferry.security.KeyHasher;

import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;

/**
 * 消费者鉴权的裁决者（对标阿里云 Model API 消费者认证：身份验证 + 权限校验），
 * 独立成 Bean 而非塞进 Controller：鉴权依赖的是两个 Mapper Bean，而数据面的入口
 * 路由 handler（ApiRoute）是 DataPlaneController 每次换代 new 出来的普通对象、
 * 拿不到容器注入——由本 Bean 承接注入，入口层只拿一个协作者。
 * <p>
 * 逐请求查 api_keys 表——创建/禁用/吊销/过期实时生效，无需热更新配合。代价是
 * 每次鉴权两次 DB 查询（身份 + 授权），换实时性；量大时可加短 TTL 缓存
 * （当前吞吐优先级下不值得引入）。
 * <p>
 * sha-256(凭证) 查 api_keys 验证身份（状态、过期逐请求实时生效），再校验该 key
 * 被授权访问<b>当前入口</b>（api_keys.api_id 单选 + api_key_grants 多选授权的并集；
 * 未授权 = 403，对标"解除授权后无法访问"）。DB 存哈希、比较的是哈希查询，
 * 凭证原文不出库。错误体按入口协议出形状（{@link Responder#error}）。
 */
@Bean(value = "apiKeyAuthorizer")
public final class ApiKeyAuthorizer {
    /** last_used_at 刷新节流：同一把 key 每分钟至多一条 UPDATE（管理页分钟级精度足够）。 */
    private static final long LAST_USED_REFRESH_MS = 60_000L;

    /** 消费者鉴权（逐请求查库）：字段名必须等于 Mapper Bean 名（接口简单名首字母小写） */
    @Autowired
    private ApiKeyMapper apiKeyMapper;
    /** 授权关系（key ↔ 多个 Model API，含权限校验）：同上，字段名即 Bean 名 */
    @Autowired
    private ApiKeyGrantMapper apiKeyGrantMapper;

    /**
     * 鉴权裁决。返回 false 前已把错误响应（401/403/500）写给客户端——调用方
     * （入口层头阶段）直接终止请求即可。入口未启用鉴权时恒 true。
     */
    public boolean authorize(ModelApiConfig api, HttpRequest request) {
        if (!api.authEnabled()) {
            return true;
        }
        String token = KeyHasher.bearer(request.getHeader("Authorization"));
        return authorizedByDb(api, request, token);
    }

    private boolean authorizedByDb(ModelApiConfig api, HttpRequest request, String token) {
        String hash = KeyHasher.sha256Hex(token);
        if (hash == null) {
            Responder.error(request, api.protocol(), 401, "invalid api key",
                    "invalid_request_error", "invalid_api_key");
            return false;
        }
        ApiKeyDO key;
        List<String> grantedApiNames;
        try {
            key = apiKeyMapper.selectActiveByHash(hash);
            grantedApiNames = key == null
                    ? Collections.<String>emptyList()
                    : apiKeyGrantMapper.selectGrantedApiNamesByHash(hash);
        } catch (RuntimeException e) {
            // fail-closed：鉴权依赖的 DB 不可用时不放行
            Responder.error(request, api.protocol(), 500, "鉴权查询失败: " + e.getMessage(),
                    "server_error", "auth_db_error");
            return false;
        }
        if (key == null || isExpired(key)) {
            Responder.error(request, api.protocol(), 401, "invalid api key",
                    "invalid_request_error", "invalid_api_key");
            return false;
        }
        if (!grantedApiNames.contains(api.name())) {
            // 身份有效但未授权本入口（对标阿里云"解除授权后无法访问"）
            Responder.error(request, api.protocol(), 403, "api key not authorized for this api",
                    "invalid_request_error", "key_not_authorized");
            return false;
        }
        // 最近使用时间：分钟级节流 + 尽力而为，失败不影响请求
        try {
            apiKeyMapper.touchLastUsed(key.getId(),
                    OffsetDateTime.now().minusSeconds(LAST_USED_REFRESH_MS / 1000));
        } catch (RuntimeException ignore) {
            // last_used_at 是管理页展示项，不构成鉴权语义
        }
        return true;
    }

    private static boolean isExpired(ApiKeyDO key) {
        return key.getExpiresAt() != null && key.getExpiresAt().isBefore(OffsetDateTime.now());
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setApiKeyMapper(ApiKeyMapper apiKeyMapper) {
        this.apiKeyMapper = apiKeyMapper;
    }

    public void setApiKeyGrantMapper(ApiKeyGrantMapper apiKeyGrantMapper) {
        this.apiKeyGrantMapper = apiKeyGrantMapper;
    }
}

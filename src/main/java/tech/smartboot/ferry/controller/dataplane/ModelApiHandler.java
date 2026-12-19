/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.dataplane;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.AsyncBodyReadUpgrade;
import tech.smartboot.feat.core.common.io.BodyInputStream;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.forward.Forwarder;
import tech.smartboot.ferry.forward.RequestInfo;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.config.RouteStrategy;
import tech.smartboot.ferry.security.KeyHasher;
import tech.smartboot.ferry.persistence.entity.ApiKeyDO;
import tech.smartboot.ferry.persistence.mapper.ApiKeyGrantMapper;
import tech.smartboot.ferry.persistence.mapper.ApiKeyMapper;
import tech.smartboot.ferry.route.RoutePlanner;
import tech.smartboot.ferry.protocol.Protocol;
import tech.smartboot.ferry.protocol.Responder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 一个模型 API 内的协议入口：鉴权、端点分发和请求体解析；模型路由交给
 * {@link RoutePlanner}，执行与上游转发交给 {@link Forwarder}。
 * <p>
 * 入口协议决定端点集合：openai（chat/completions、completions、embeddings、models）
 * 或 anthropic（messages、models）。鉴权统一走 {@code Authorization: Bearer}——
 * 与入口协议无关，Anthropic SDK 用自定义头传即可。
 */
final class ModelApiHandler implements RouterHandler {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String EP_CHAT = "/v1/chat/completions";
    private static final String EP_COMPLETIONS = "/v1/completions";
    private static final String EP_EMBEDDINGS = "/v1/embeddings";
    private static final String EP_MODELS = "/v1/models";
    private static final String EP_MESSAGES = Protocol.EP_MESSAGES;
    private static final int MAX_ASYNC_BODY = 16 * 1024 * 1024;
    private static final int MAX_BODY_SIZE = 8 * 1024 * 1024;

    private final Forwarder forwarder;
    private final ModelApiConfig api;
    private final RoutePlanner routePlanner;
    /**
     * DB 模式下非 null（RouterTable 注入的 mapper bean）：消费者鉴权逐请求查
     * api_keys 表——创建/禁用/吊销/过期实时生效，无需热更新配合。
     * null = YAML 模式，回退到快照明文白名单比对。代价是每次鉴权两次 DB 查询
     * （身份 + 授权），换实时性；量大时可加短 TTL 缓存（当前吞吐优先级下不值得引入）。
     */
    private final ApiKeyMapper apiKeyMapper;
    /** DB 模式下非 null：授权关系（key ↔ 多个 Model API，含权限校验） */
    private final ApiKeyGrantMapper apiKeyGrantMapper;
    /** 路由代表载入时刻：anthropic /v1/models 的 created_at（见 anthropicModelsJson） */
    private final long loadedAtMillis = System.currentTimeMillis();

    ModelApiHandler(Forwarder forwarder, ModelApiConfig api, ApiKeyMapper apiKeyMapper,
                    ApiKeyGrantMapper apiKeyGrantMapper) {
        this.forwarder = forwarder;
        this.api = api;
        this.routePlanner = new RoutePlanner(api);
        this.apiKeyMapper = apiKeyMapper;
        this.apiKeyGrantMapper = apiKeyGrantMapper;
    }

    @Override
    public void onHeaderComplete(HttpEndpoint request) throws IOException {
        if (!authorized(request) || !precheck(request)) {
            return;
        }
        long contentLength = request.getContentLength();
        if (contentLength > 0 && contentLength <= MAX_ASYNC_BODY && request.getUpgrade() == null) {
            request.setUpgrade(new AsyncBodyReadUpgrade(request, (int) contentLength));
        }
    }

    /**
     * 消费者鉴权（对标阿里云 Model API 消费者认证：身份验证 + 权限校验）。
     * <p>
     * DB 模式（mapper 非 null）：sha-256(凭证) 查 api_keys 验证身份（状态、过期逐请求实时生效），
     * 再校验该 key 被授权访问<b>当前入口</b>（api_keys.api_id 单选 + api_key_grants 多选授权的并集；
     * 未授权 = 403，对标"解除授权后无法访问"）。成功后顺手 touch last_used_at（供管理页
     * "最近使用"）。DB 存哈希、比较的是哈希查询，凭证原文不出库。
     * YAML 模式：快照白名单明文常量时间比对（配置原值，入口级无授权粒度）。
     */
    private boolean authorized(HttpRequest request) {
        if (!api.authEnabled()) {
            return true;
        }
        String token = bearer(request.getHeader("Authorization"));
        if (apiKeyMapper != null) {
            return authorizedByDb(request, token);
        }
        byte[] supplied = token.getBytes(UTF8);
        for (String key : api.apiKeys()) {
            if (MessageDigest.isEqual(key.getBytes(UTF8), supplied)) {
                return true;
            }
        }
        Responder.error(request, 401, "invalid api key", "invalid_request_error", "invalid_api_key");
        return false;
    }

    private boolean authorizedByDb(HttpRequest request, String token) {
        String hash = KeyHasher.sha256Hex(token);
        if (hash == null) {
            Responder.error(request, 401, "invalid api key", "invalid_request_error", "invalid_api_key");
            return false;
        }
        ApiKeyDO key;
        List<String> grantedApiNames;
        try {
            key = apiKeyMapper.selectActiveByHash(hash);
            grantedApiNames = key == null
                    ? java.util.Collections.<String>emptyList()
                    : apiKeyGrantMapper.selectGrantedApiNamesByHash(hash);
        } catch (RuntimeException e) {
            // fail-closed：鉴权依赖的 DB 不可用时不放行
            Responder.error(request, 500, "鉴权查询失败: " + e.getMessage(), "server_error", "auth_db_error");
            return false;
        }
        if (key == null || isExpired(key)) {
            Responder.error(request, 401, "invalid api key", "invalid_request_error", "invalid_api_key");
            return false;
        }
        if (!grantedApiNames.contains(api.name())) {
            // 身份有效但未授权本入口（对标阿里云"解除授权后无法访问"）
            Responder.error(request, 403, "api key not authorized for this api",
                    "invalid_request_error", "key_not_authorized");
            return false;
        }
        // 最近使用时间：尽力而为，失败不影响请求
        try {
            apiKeyMapper.touchLastUsed(key.getId());
        } catch (RuntimeException ignore) {
            // last_used_at 是管理页展示项，不构成鉴权语义
        }
        return true;
    }

    private static boolean isExpired(ApiKeyDO key) {
        return key.getExpiresAt() != null && key.getExpiresAt().isBefore(OffsetDateTime.now());
    }

    private static String bearer(String authorization) {
        if (authorization == null) {
            return "";
        }
        String v = authorization.trim();
        if (v.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return v.substring(7).trim();
        }
        return v;
    }

    /**
     * 端点分发按入口协议：openai 是 chat/completions + completions + embeddings + models；
     * anthropic 是 messages + models。模型列表本地返回（各自协议的形状），其余 POST 走转发。
     */
    private boolean precheck(HttpRequest request) {
        String endpoint = endpointOf(request);
        boolean anthropic = Protocol.isAnthropic(api.protocol());
        if (EP_MODELS.equals(endpoint)) {
            if (!"GET".equalsIgnoreCase(request.getMethod())) {
                Responder.error(request, 405, "method not allowed: " + request.getMethod(),
                        "invalid_request_error", "method_not_allowed");
            } else {
                Responder.json(request, 200, anthropic ? api.anthropicModelsJson(loadedAtMillis) : api.modelsJson());
            }
            return false;
        }
        if (anthropic) {
            if (!EP_MESSAGES.equals(endpoint)) {
                Responder.error(request, 404, "unknown endpoint: " + endpoint,
                        "invalid_request_error", "not_found_error");
                return false;
            }
        } else if (!EP_CHAT.equals(endpoint) && !EP_COMPLETIONS.equals(endpoint) && !EP_EMBEDDINGS.equals(endpoint)) {
            Responder.error(request, 404, "unknown endpoint: " + endpoint, "invalid_request_error", "unknown_endpoint");
            return false;
        }
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            Responder.error(request, 405, "method not allowed: " + request.getMethod(),
                    "invalid_request_error", "method_not_allowed");
            return false;
        }
        String contentType = request.getHeader("Content-Type");
        if (contentType == null || !contentType.toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) {
            Responder.error(request, 415, "Content-Type must be application/json",
                    "invalid_request_error", "unsupported_media_type");
            return false;
        }
        return true;
    }

    @Override
    public void handle(Context ctx) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void onClose(HttpEndpoint request) {
        forwarder.onConnectionClosed(request);
    }

    @Override
    public void handle(Context ctx, CompletableFuture<Void> future) throws Throwable {
        HttpRequest request = ctx.Request;

        JSONObject payload;
        try {
            byte[] raw = readBody(request);
            if (raw.length == 0) {
                Responder.error(request, 400, "请求体为空", "invalid_request_error", "empty_body");
                future.complete(null);
                return;
            }
            payload = JSON.parseObject(new String(raw, UTF8));
            if (payload == null) {
                throw new IllegalArgumentException("请求体不是合法的 JSON 对象");
            }
        } catch (PayloadTooLargeException e) {
            Responder.error(request, 413, e.getMessage(), "invalid_request_error", "request_too_large");
            future.complete(null);
            return;
        } catch (RuntimeException e) {
            String message = e.getMessage() == null || e.getMessage().trim().isEmpty()
                    ? "请求体不是合法 JSON"
                    : e.getMessage();
            Responder.error(request, 400, message, "invalid_request_error", "invalid_json");
            future.complete(null);
            return;
        } catch (IOException e) {
            Responder.error(request, 400, "读取请求体失败: " + e.getMessage(), "invalid_request_error", "body_read_error");
            future.complete(null);
            return;
        }

        String model = payload.getString("model");
        if (model == null || model.trim().isEmpty()) {
            Responder.error(request, 400, "缺少 model 字段", "invalid_request_error", "missing_model");
            future.complete(null);
            return;
        }

        List<RouteStrategy> candidates = routePlanner.plan(model.trim());
        if (candidates.isEmpty()) {
            Responder.error(request, 404, "模型未配置: " + model + "（该入口下可用: " + api.exposedModels() + "）",
                    "invalid_request_error", "model_not_found");
            future.complete(null);
            return;
        }

        forwarder.forward(request, future, candidates, payload,
                new RequestInfo(api.name(), model.trim(), clientKeyHash(request),
                        api.protocol(), endpointOf(request)));
    }

    /**
     * 消费者归因指纹：入口启用鉴权才有（hash 过的 key，拿不回原文）。
     */
    private String clientKeyHash(HttpRequest request) {
        if (!api.authEnabled()) {
            return null;
        }
        return KeyHasher.hash(bearer(request.getHeader("Authorization")));
    }

    private String endpointOf(HttpRequest request) {
        String endpoint = api.strip(request.getRequestURI());
        return endpoint != null && endpoint.startsWith("/") ? endpoint : request.getRequestURI();
    }

    private static final class PayloadTooLargeException extends IllegalArgumentException {
        private PayloadTooLargeException(String message) {
            super(message);
        }
    }

    private static byte[] readBody(HttpRequest request) throws IOException {
        int max = MAX_BODY_SIZE;
        long contentLength = request.getContentLength();
        BodyInputStream in = request.getInputStream();
        if (contentLength > max) {
            throw new PayloadTooLargeException("请求体过大: " + contentLength + " bytes，上限 " + max);
        }
        if (contentLength > 0) {
            byte[] buf = new byte[(int) contentLength];
            int offset = 0;
            while (offset < buf.length) {
                int read = in.read(buf, offset, buf.length - offset);
                if (read < 0) {
                    break;
                }
                offset += read;
            }
            if (offset == buf.length) {
                return buf;
            }
            byte[] smaller = new byte[offset];
            System.arraycopy(buf, 0, smaller, 0, offset);
            return smaller;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        byte[] buf = new byte[4096];
        int read;
        while ((read = in.read(buf)) > 0) {
            out.write(buf, 0, read);
            if (out.size() > max) {
                throw new PayloadTooLargeException("请求体过大，上限 " + max + " bytes");
            }
        }
        return out.toByteArray();
    }
}

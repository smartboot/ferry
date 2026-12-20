/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.dataplane;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.AsyncBodyReadUpgrade;
import tech.smartboot.feat.core.common.HeaderName;
import tech.smartboot.feat.core.common.HeaderValue;
import tech.smartboot.feat.core.common.io.BodyInputStream;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.config.FallbackConfig;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.config.ModelConfig;
import tech.smartboot.ferry.config.RouteStrategy;
import tech.smartboot.ferry.protocol.Protocol;
import tech.smartboot.ferry.protocol.Responder;
import tech.smartboot.ferry.security.KeyHasher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 一个模型 API 内的协议入口：鉴权裁决、端点分发、请求体读取与模型路由
 * （公开模型名 → 有序候选链：按权重选主候选、其余按权重降序、追加去重后的
 * 显式 fallback——纯配置决策，不触碰网络）；鉴权实现在 {@link ApiKeyAuthorizer}，
 * 执行与上游转发交给 {@link Forwarder}。
 * <p>
 * 入口协议决定端点集合（{@link Protocol#clientEndpoints}）：openai
 * （chat/completions、completions、embeddings、models）或 anthropic（messages、models）。
 * 鉴权统一走 {@code Authorization: Bearer}——与入口协议无关，Anthropic SDK
 * 用自定义头传即可。错误体按入口协议出形状（{@link Responder#error}）。
 */
final class ModelApiHandler implements RouterHandler {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    /** 请求体上限：头阶段按 Content-Length 直接拒，body 阶段（分块流）兜底量。 */
    private static final int MAX_BODY_SIZE = 8 * 1024 * 1024;

    private final Forwarder forwarder;
    private final ModelApiConfig api;
    /** 消费者鉴权裁决（Bean，由 DataPlaneController 注入）。 */
    private final ApiKeyAuthorizer apiKeyAuthorizer;
    /** 该入口所属路由表构建自的配置代装载时刻（anthropic /v1/models 的 created_at，见 anthropicModelsJson） */
    private final long loadedAtMillis;

    ModelApiHandler(Forwarder forwarder, ModelApiConfig api, ApiKeyAuthorizer apiKeyAuthorizer,
                    long loadedAtMillis) {
        this.forwarder = forwarder;
        this.api = api;
        this.apiKeyAuthorizer = apiKeyAuthorizer;
        this.loadedAtMillis = loadedAtMillis;
    }

    @Override
    public void onHeaderComplete(HttpEndpoint request) throws IOException {
        if (!apiKeyAuthorizer.authorize(api, request) || !precheck(request)) {
            return;
        }
        long contentLength = request.getContentLength();
        if (contentLength > 0 && contentLength <= MAX_BODY_SIZE && request.getUpgrade() == null) {
            request.setUpgrade(new AsyncBodyReadUpgrade(request, (int) contentLength));
        }
    }

    // ------------------------------------------------------------------ 端点分发与预检

    /**
     * 端点分发按入口协议（{@link Protocol#clientEndpoints}）：模型列表 GET 本地返回
     * （各自协议的形状），其余 POST 走转发。请求体超限在这里按 Content-Length 直接拒
     * （413），不进异步读取——客户端不必白传 8MB 之后才收到错误。
     */
    private boolean precheck(HttpRequest request) {
        String endpoint = endpointOf(request);
        boolean anthropic = Protocol.isAnthropic(api.protocol());
        if (Protocol.CEP_MODELS.equals(endpoint)) {
            if (!"GET".equalsIgnoreCase(request.getMethod())) {
                Responder.error(request, api.protocol(), 405, "method not allowed: " + request.getMethod(),
                        "invalid_request_error", "method_not_allowed");
            } else {
                Responder.json(request, 200,
                        anthropic ? api.anthropicModelsJson(loadedAtMillis) : api.modelsJson());
            }
            return false;
        }
        if (!Protocol.clientEndpoints(api.protocol()).contains(endpoint)) {
            Responder.error(request, api.protocol(), 404, "unknown endpoint: " + endpoint,
                    "invalid_request_error", anthropic ? "not_found_error" : "unknown_endpoint");
            return false;
        }
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            Responder.error(request, api.protocol(), 405, "method not allowed: " + request.getMethod(),
                    "invalid_request_error", "method_not_allowed");
            return false;
        }
        String contentType = request.getHeader(HeaderName.CONTENT_TYPE);
        if (contentType == null || !contentType.toLowerCase(java.util.Locale.ROOT).startsWith(HeaderValue.ContentType.APPLICATION_JSON)) {
            Responder.error(request, api.protocol(), 415, "Content-Type must be application/json",
                    "invalid_request_error", "unsupported_media_type");
            return false;
        }
        if (request.getContentLength() > MAX_BODY_SIZE) {
            Responder.error(request, api.protocol(), 413,
                    "请求体过大: " + request.getContentLength() + " bytes，上限 " + MAX_BODY_SIZE,
                    "invalid_request_error", "request_too_large");
            return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ 请求体与转发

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
                Responder.error(request, api.protocol(), 400, "请求体为空",
                        "invalid_request_error", "empty_body");
                future.complete(null);
                return;
            }
            payload = JSON.parseObject(new String(raw, UTF8));
            if (payload == null) {
                throw new IllegalArgumentException("请求体不是合法的 JSON 对象");
            }
        } catch (PayloadTooLargeException e) {
            Responder.error(request, api.protocol(), 413, e.getMessage(),
                    "invalid_request_error", "request_too_large");
            future.complete(null);
            return;
        } catch (RuntimeException e) {
            String message = e.getMessage() == null || e.getMessage().trim().isEmpty()
                    ? "请求体不是合法 JSON"
                    : e.getMessage();
            Responder.error(request, api.protocol(), 400, message, "invalid_request_error", "invalid_json");
            future.complete(null);
            return;
        } catch (IOException e) {
            Responder.error(request, api.protocol(), 400, "读取请求体失败: " + e.getMessage(),
                    "invalid_request_error", "body_read_error");
            future.complete(null);
            return;
        }

        String model = payload.getString("model");
        if (model == null || model.trim().isEmpty()) {
            Responder.error(request, api.protocol(), 400, "缺少 model 字段",
                    "invalid_request_error", "missing_model");
            future.complete(null);
            return;
        }

        List<RouteStrategy> candidates = planCandidates(model.trim());
        if (candidates.isEmpty()) {
            Responder.error(request, api.protocol(), 404,
                    "模型未配置: " + model + "（该入口下可用: " + api.exposedModels() + "）",
                    "invalid_request_error", "model_not_found");
            future.complete(null);
            return;
        }

        forwarder.forward(request, future, candidates, payload,
                new RequestInfo(api.name(), model.trim(), clientKeyHash(request),
                        api.protocol(), endpointOf(request)));
    }

    // ------------------------------------------------------------------ 模型路由（纯配置决策）

    /**
     * 把公开模型名解析为不可变的有序候选计划：按权重选主候选、其余按权重降序排列，
     * 再追加去重后的显式 fallback。不触碰网络与运行时 Provider 资源
     * （{@code ModelApiConfig} 与 {@code RouteStrategy} 均为不可变快照值对象）。
     * <p>
     * 与两个"路由"概念区分：feat 的 {@code Router} 是 HTTP 路径表，DataPlaneController
     * 负责持有与换代那张表；这里做的是模型 → 候选链的规划。
     */
    private List<RouteStrategy> planCandidates(String requestModel) {
        ModelConfig model = api.model(requestModel);
        if (model == null) {
            return Collections.emptyList();
        }

        List<RouteStrategy> strategies = new ArrayList<RouteStrategy>(model.variants());

        // Choose one weighted primary; order remaining variants by descending weight.
        RouteStrategy primary = pickByWeight(strategies);
        strategies.remove(primary);
        strategies.sort((a, b) -> Integer.compare(b.weight(), a.weight()));
        strategies.add(0, primary);

        // Explicit fallbacks follow model variants in configuration order.
        Set<String> seen = new HashSet<String>();
        for (RouteStrategy strategy : strategies) {
            seen.add(candidateKey(strategy.provider(), normalizeModel(strategy.upstreamModel(), requestModel)));
        }
        for (FallbackConfig fallback : api.fallback()) {
            String upstreamModel = normalizeModel(fallback.model(), requestModel);
            if (seen.add(candidateKey(fallback.provider(), upstreamModel))) {
                strategies.add(new RouteStrategy(fallback.provider(), upstreamModel, 0));
            }
        }

        List<RouteStrategy> candidates = new ArrayList<RouteStrategy>(strategies.size());
        for (RouteStrategy strategy : strategies) {
            candidates.add(new RouteStrategy(strategy.provider(),
                    normalizeModel(strategy.upstreamModel(), requestModel), strategy.weight()));
        }
        return Collections.unmodifiableList(candidates);
    }

    private static String normalizeModel(String configuredModel, String requestModel) {
        return configuredModel == null || configuredModel.trim().isEmpty() ? requestModel : configuredModel;
    }

    private static String candidateKey(String provider, String model) {
        return provider.length() + ":" + provider + model;
    }

    private static RouteStrategy pickByWeight(List<RouteStrategy> strategies) {
        long total = 0;
        for (RouteStrategy strategy : strategies) {
            total += Math.max(0, strategy.weight());
        }
        if (total <= 0) {
            return strategies.get(0);
        }
        long hit = ThreadLocalRandom.current().nextLong(total);
        for (RouteStrategy strategy : strategies) {
            hit -= Math.max(0, strategy.weight());
            if (hit < 0) {
                return strategy;
            }
        }
        return strategies.get(0);
    }

    /**
     * 消费者归因指纹：入口启用鉴权才有（hash 过的 key，拿不回原文）。
     */
    private String clientKeyHash(HttpRequest request) {
        if (!api.authEnabled()) {
            return null;
        }
        return KeyHasher.hash(KeyHasher.bearer(request.getHeader(HeaderName.AUTHORIZATION)));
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
                throw new PayloadTooLargeException("请求体过大，上限 " + max);
            }
        }
        return out.toByteArray();
    }
}

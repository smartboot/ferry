/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.controller.dataplane;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.annotation.PreDestroy;
import tech.smartboot.feat.core.client.HttpPost;
import tech.smartboot.feat.core.client.HttpRest;
import tech.smartboot.feat.core.client.HttpResponse;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.ferry.config.RouteStrategy;
import tech.smartboot.ferry.metrics.UsageMetrics;
import tech.smartboot.ferry.protocol.Protocol;
import tech.smartboot.ferry.protocol.Wire;
import tech.smartboot.ferry.protocol.adapter.ConversionException;
import tech.smartboot.ferry.protocol.adapter.MessageConverter;
import tech.smartboot.ferry.protocol.adapter.StreamRelay;
import tech.smartboot.ferry.provider.ProviderConnection;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Executes an ordered list of provider candidates. The execution layer owns retries,
 * response relay, cancellation and per-request cleanup; it does not decide routes.
 * <p>
 * 协议接线按<b>每个候选</b>计算（ADR-010）：客户端协议与候选上游协议相同 → 字节透传；
 * 不同 → 请求体经 {@link MessageConverter} 转换、响应经它（非流式）或 {@link StreamRelay}
 * （流式）转换。流式路径统一走 StreamRelay——透传方向它只做旁路解析（[DONE] / message_stop
 * / usage），转换方向逐事件翻译。
 * <p>
 * Bean order is lower than {@code ProviderRegistry} so that on shutdown this layer
 * cancels in-flight work before upstream HttpClients are closed.
 * <p>
 * 计量与访问日志在这里收口：每个请求恰好一条终态记录（指标 + 一行访问日志），
 * 终态信息由 {@link ForwardContext} 承载。
 */
@Bean(value = "forwarder", order = 50)
public final class Forwarder {
    private static final Logger LOGGER = LoggerFactory.getLogger(Forwarder.class);
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_RELAY_BODY = 16 * 1024 * 1024;
    private static final byte[] USAGE_NEEDLE = "\"usage\"".getBytes(Charset.forName("UTF-8"));
    /** 客户端主动断连的记账状态码（nginx 同款约定：499 = client closed request）。 */
    private static final int CLIENT_CLOSED = 499;
    private static final Set<String> HOP_BY_HOP = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList("connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
                    "proxy-connection", "te", "trailer", "transfer-encoding", "upgrade", "content-length")));
    /**
     * Feat HttpClient 收到 {@code Content-Encoding: gzip} 的上游响应时会自动解压，
     * onResponseBody 给到的已是明文字节。此时 Content-Encoding 头必须一并剥离——
     * 头说 gzip、体是明文，客户端会尝试二次解压而失败。Content-Length 同理（长度已变）。
     */
    private static final String STRIP_AFTER_UPSTREAM_DECOMPRESSION = "content-encoding";

    @Autowired
    private ProviderRegistry providerRegistry;
    /** 可为 null（测试直接 new Forwarder 时）：所有计量调用都要判空。 */
    @Autowired
    private UsageMetrics usageMetrics;

    private final Map<HttpRequest, ForwardContext> inflight =
            new ConcurrentHashMap<HttpRequest, ForwardContext>();

    public void setProviderRegistry(ProviderRegistry providerRegistry) {
        this.providerRegistry = providerRegistry;
    }

    public void setUsageMetrics(UsageMetrics usageMetrics) {
        this.usageMetrics = usageMetrics;
    }

    /**
     * Executes the ordered provider candidates for this request.
     *
     * @param info request attribution: api / model / keyHash / 客户端协议与端点
     */
    public void forward(HttpRequest request, CompletableFuture<Void> future,
                        List<RouteStrategy> candidates, JSONObject payload, RequestInfo info) {
        if (providerRegistry == null || !providerRegistry.isReady()) {
            writeGatewayError(request, future, 503, "gateway not ready", info.clientProtocol());
            return;
        }
        if (candidates == null || candidates.isEmpty()) {
            writeGatewayError(request, future, 502, "no provider candidates", info.clientProtocol());
            return;
        }
        ForwardContext forwardContext = new ForwardContext(request, payload, future, info, System.nanoTime());
        inflight.put(request, forwardContext);
        if (usageMetrics != null) {
            usageMetrics.requestStarted(info.api(), info.model(), info.keyHash());
        }
        try {
            attempt(forwardContext, candidates, 0);
        } catch (Throwable error) {
            writeFailure(forwardContext, 502, "unable to start provider request");
        }
    }

    private void attempt(final ForwardContext ctx, final List<RouteStrategy> candidates, final int index) {
        final RequestInfo info = ctx.info;
        if (ctx.finished.get()) {
            return;
        }
        if (index >= candidates.size()) {
            writeFailure(ctx, 502, "all provider candidates failed");
            return;
        }

        final RouteStrategy route = candidates.get(index);
        final ProviderConnection connection = providerRegistry.connection(route.provider());
        if (connection == null) {
            attempt(ctx, candidates, index + 1);
            return;
        }
        // 终态归因维度：改写候选 = 指定的上游模型名；透传候选 = 公开模型名。
        // 在协议接线之前登记——上游请求发出前就要可供记账（早夭路径也归因正确）
        ctx.attemptService(route.provider(), effectiveUpstreamModel(route, ctx));
        if (!ctx.bindAttempt(connection)) {
            // 请求已终态（如客户端断连抢先收口）；这次调用没有 acquire，无需清理
            return;
        }

        final int generation = ctx.nextGeneration();
        final boolean streaming = Boolean.TRUE.equals(ctx.payload.getBoolean("stream"));
        final String upstreamProtocol = connection.service().protocol();
        final boolean cross = Wire.crossProtocol(info.clientProtocol(), upstreamProtocol);

        // 协议接线与请求体转换都可能明确失败（无对应端点 / 语义不可映射）——
        // 这类失败与上游无关：跳过该候选，全部不可用时回 400 说明原因。
        final String upstreamEndpoint;
        final JSONObject outgoing;
        try {
            upstreamEndpoint = Wire.upstreamEndpoint(info.clientProtocol(), info.clientEndpoint(), upstreamProtocol);
            outgoing = outgoingPayload(ctx, info, route, cross);
        } catch (ConversionException e) {
            skipCandidate(ctx, candidates, index, generation, connection, e);
            return;
        } catch (IllegalArgumentException e) {
            // Wire 的端点无映射：与语义不可转换同等待遇
            skipCandidate(ctx, candidates, index, generation, connection, new ConversionException(e.getMessage()));
            return;
        }

        final ByteArrayOutputStream buffered = new ByteArrayOutputStream(1024);
        final StreamRelay relay = streaming
                ? StreamRelay.create(info.clientProtocol(), upstreamProtocol, info.model())
                : null;
        final java.util.concurrent.atomic.AtomicBoolean responseHeadersPrepared =
                new java.util.concurrent.atomic.AtomicBoolean();
        HttpRest rest = null;
        try {
            final HttpPost post = connection.client(upstreamEndpoint);
            rest = post.postJson(outgoing)
                    .onResponseHeader(response -> {
                        if (!ctx.isCurrent(generation)) {
                            return;
                        }
                        int status = response.statusCode();
                        if (retryableStatus(status) && index + 1 < candidates.size()) {
                            LOGGER.info("Upstream " + route.provider() + " returned " + status
                                    + "; trying next candidate");
                            recordUpstreamFailure(ctx, route.provider(), true);
                            ctx.releaseAttempt(connection);
                            attempt(ctx, candidates, index + 1);
                            post.close();
                        }
                    })
                    .onResponseBody((response, bytes, end) -> {
                        if (!ctx.isCurrent(generation)) {
                            return;
                        }
                        try {
                            if (streaming && response.statusCode() >= 200 && response.statusCode() < 300) {
                                if (bytes != null && bytes.length > 0) {
                                    byte[] out = relay.accept(bytes);
                                    if (responseHeadersPrepared.compareAndSet(false, true)) {
                                        prepareDownstreamResponse(ctx, response);
                                    }
                                    // A write attempt may commit the response even when it throws.
                                    ctx.responseStarted = true;
                                    if (out.length > 0) {
                                        ctx.bytesOut.addAndGet(out.length);
                                        ctx.request.getResponse().write(out);
                                        ctx.request.getResponse().getOutputStream().flush();
                                    }
                                }
                                if (end) {
                                    if (responseHeadersPrepared.compareAndSet(false, true)) {
                                        prepareDownstreamResponse(ctx, response);
                                    }
                                    byte[] tail = relay.finish();
                                    if (tail.length > 0) {
                                        ctx.responseStarted = true;
                                        ctx.bytesOut.addAndGet(tail.length);
                                        ctx.request.getResponse().write(tail);
                                        ctx.request.getResponse().getOutputStream().flush();
                                    }
                                    long[] usage = relay.usage();
                                    if (usage != null) {
                                        ctx.usageTokens(usage[0], usage[1], usage[2], usage[3]);
                                    }
                                }
                                if (end) {
                                    finish(ctx);
                                }
                                return;
                            }

                            if (bytes != null && bytes.length > 0) {
                                if (buffered.size() + bytes.length > MAX_RELAY_BODY) {
                                    throw new IOException("upstream response exceeds " + MAX_RELAY_BODY + " bytes");
                                }
                                buffered.write(bytes);
                            }
                            if (end) {
                                byte[] body = buffered.toByteArray();
                                // usage 从上游原始响应提取（applyUsageObject 兼容两种协议字段名），
                                // 必须在跨协议转换之前做：转换后的 body 不再是上游原生形状
                                applyJsonUsage(ctx, body);
                                if (cross) {
                                    body = convertJsonResponse(info, upstreamProtocol, body,
                                            response.statusCode());
                                }
                                if (responseHeadersPrepared.compareAndSet(false, true)) {
                                    prepareDownstreamResponse(ctx, response);
                                }
                                tech.smartboot.feat.core.server.HttpResponse downstream = ctx.request.getResponse();
                                if (body.length > 0) {
                                    ctx.responseStarted = true;
                                    ctx.bytesOut.addAndGet(body.length);
                                    downstream.write(body);
                                }
                                finish(ctx);
                            }
                        } catch (Throwable error) {
                            failAttempt(ctx, candidates, index, generation, streaming, connection, error);
                        }
                    })
                    .onFailure(error -> failAttempt(ctx, candidates, index, generation, streaming,
                            connection, error));

            if (!ctx.attachRest(generation, rest)) {
                closeRest(rest);
                ctx.releaseAttempt(connection);
                return;
            }
            if (!ctx.isCurrent(generation)) {
                closeRest(rest);
                ctx.releaseAttempt(connection);
                return;
            }
            rest.submit();
        } catch (Throwable error) {
            if (rest != null) {
                closeRest(rest);
            }
            failAttempt(ctx, candidates, index, generation, streaming, connection, error);
        }
    }

    // ------------------------------------------------------------------ 协议接线

    /**
     * 该候选发往上游的模型名（计费/归因维度）：改写 = 指定名；透传 = 请求体 model
     * （与 {@link #outgoingPayload} 的取值口径一致）。
     */
    private static String effectiveUpstreamModel(RouteStrategy route, ForwardContext ctx) {
        String upstreamModel = route.upstreamModel();
        if (upstreamModel == null || upstreamModel.trim().isEmpty()) {
            upstreamModel = ctx.payload.getString("model");
        }
        return upstreamModel == null ? "" : upstreamModel;
    }

    /**
     * 本次候选要发给上游的请求体：同协议 → 原载荷改写 model 字段（未知字段透传）；
     * 跨协议 → {@link MessageConverter} 语义转换（转换结果按"上游模型名"缓存——
     * 同名上游模型的转换在多个候选间只算一次；不同名各转各的）。
     */
    private static JSONObject outgoingPayload(ForwardContext ctx, RequestInfo info,
                                              RouteStrategy route, boolean cross) {
        String upstreamModel = route.upstreamModel();
        if (upstreamModel == null || upstreamModel.trim().isEmpty()) {
            upstreamModel = ctx.payload.getString("model");
        }
        if (!cross) {
            JSONObject outgoing = JSON.parseObject(ctx.payload.toJSONString());
            outgoing.put("model", upstreamModel);
            return outgoing;
        }
        final JSONObject source = ctx.payload;
        final String model = upstreamModel;
        return ctx.convertedPayload(model, new java.util.function.Function<String, JSONObject>() {
            @Override
            public JSONObject apply(String key) {
                return Protocol.isAnthropic(info.clientProtocol())
                        ? MessageConverter.openAiRequestFromAnthropic(source, key)
                        : MessageConverter.anthropicRequestFromOpenAi(source, key);
            }
        });
    }

    /**
     * 跨协议的非流式响应转换。2xx → 语义转换（choices/content/message 结构；
     * 转不动就抛 {@link ConversionException} 交给候选切换）；非 2xx → 错误结构
     * 包装（{"error":...} ↔ {"type":"error",...}），尽力而为、永不抛——错误体原样
     * 给出去至少状态码是对的。
     */
    private static byte[] convertJsonResponse(RequestInfo info, String upstreamProtocol,
                                              byte[] body, int status) throws ConversionException {
        if (body.length == 0) {
            return body;
        }
        boolean anthropicUpstream = Protocol.isAnthropic(upstreamProtocol);
        JSONObject parsed;
        try {
            parsed = JSON.parseObject(new String(body, UTF8));
        } catch (RuntimeException e) {
            parsed = null;
        }
        if (parsed == null) {
            return body;
        }
        boolean success = status >= 200 && status < 300;
        if (!success) {
            JSONObject converted = convertErrorShape(parsed, anthropicUpstream);
            return converted == null ? body : converted.toJSONString().getBytes(UTF8);
        }
        if (anthropicUpstream) {
            return MessageConverter.openAiResponseFromAnthropic(parsed, info.model())
                    .toJSONString().getBytes(UTF8);
        }
        return MessageConverter.anthropicResponseFromOpenAi(parsed, info.model())
                .toJSONString().getBytes(UTF8);
    }

    /**
     * 错误结构包装：openai 形态 {"error":{...}} ↔ anthropic 形态 {"type":"error","error":{...}}。
     * 结构对不上返回 null（调用方回退为原样透传）。
     */
    private static JSONObject convertErrorShape(JSONObject upstreamBody, boolean anthropicUpstream) {
        try {
            if (anthropicUpstream) {
                // anthropic 上游错误 → openai 客户端
                JSONObject error = upstreamBody.getJSONObject("error");
                if (error == null || !upstreamBody.containsKey("error")) {
                    return null;
                }
                JSONObject converted = new JSONObject();
                converted.put("error", error);
                return converted;
            }
            // openai 上游错误 → anthropic 客户端
            JSONObject error = upstreamBody.getJSONObject("error");
            if (error == null) {
                return null;
            }
            JSONObject converted = new JSONObject();
            converted.put("type", "error");
            converted.put("error", error);
            return converted;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Retryable upstream statuses: transient failures (5xx, 429, 408) and
     * authentication failures (401) — the latter enables credential-level
     * failover: when one provider's API key is invalid/expired, try the next
     * provider which may still have working credentials.
     * <p>
     * 重试到最后一个候选时，条件 {@code index + 1 < candidates.size()} 为 false，
     * 该候选的原始响应（含 401）直接透传给客户端——不需要额外的状态追踪。
     */
    private static boolean retryableStatus(int status) {
        return status == 401 || status == 408 || status == 429 || (status >= 500 && status < 600);
    }

    /**
     * 首字时间与终态状态码在这里登记（prepareDownstreamResponse 每个请求至多一次）。
     */
    private static void prepareDownstreamResponse(ForwardContext ctx, HttpResponse upstream) {
        ctx.responseSubmitted(upstream.statusCode());
        tech.smartboot.feat.core.server.HttpResponse downstream = ctx.request.getResponse();
        downstream.setHttpStatus(upstream.statusCode(),
                upstream.getReasonPhrase() == null ? "Upstream" : upstream.getReasonPhrase());
        Set<String> excluded = new HashSet<String>(HOP_BY_HOP);
        excluded.add(STRIP_AFTER_UPSTREAM_DECOMPRESSION);
        // RFC 9110: Connection may nominate additional hop-by-hop fields.
        String connection = upstream.getHeader("Connection");
        if (connection != null) {
            for (String token : connection.split(",")) {
                String header = token.trim().toLowerCase(Locale.ROOT);
                if (!header.isEmpty()) {
                    excluded.add(header);
                }
            }
        }
        Collection<String> names = upstream.getHeaderNames();
        for (String name : names) {
            if (name == null || excluded.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            Collection<String> values = upstream.getHeaders(name);
            if (values == null || values.isEmpty()) {
                continue;
            }
            boolean first = true;
            for (String value : values) {
                if (value == null) {
                    continue;
                }
                if (first) {
                    downstream.setHeader(name, value);
                    first = false;
                } else {
                    downstream.addHeader(name, value);
                }
            }
        }
    }

    // ------------------------------------------------------------------ usage 提取

    /**
     * 非流式响应的 usage 提取：先在字节里找 {@code "usage"} 再解析，绝大多数响应一次
     * indexOf 就排除。字段名按上游协议取（prompt/completion 或 input/output）。
     */
    private static void applyJsonUsage(ForwardContext ctx, byte[] body) {
        if (body.length == 0 || indexOf(body, USAGE_NEEDLE) < 0) {
            return;
        }
        try {
            JSONObject json = JSON.parseObject(new String(body, UTF8));
            applyUsageObject(ctx, json == null ? null : json.getJSONObject("usage"));
        } catch (RuntimeException ignored) {
            // 解析失败不影响转发结果，只是这次没有 token 记录
        }
    }

    static void applyUsageObject(ForwardContext ctx, JSONObject usage) {
        if (usage == null) {
            return;
        }
        // OpenAI 形状（prompt_tokens / completion_tokens / prompt_tokens_details.cached_tokens）
        long[] tokens = tech.smartboot.ferry.protocol.adapter.StreamRelay.openAiUsageOf(usage);
        if (tokens != null) {
            ctx.usageTokens(tokens[0], tokens[1], tokens[2], tokens[3]);
            return;
        }
        // Anthropic 形状（input_tokens / output_tokens / cache_creation / cache_read）：
        // input_tokens 不含缓存部分，总输入 = 三者相加
        Long input = usage.getLong("input_tokens");
        Long output = usage.getLong("output_tokens");
        if (input == null && output == null) {
            return;
        }
        long[] cache = tech.smartboot.ferry.protocol.adapter.StreamRelay.anthropicInputUsageOf(usage);
        if (cache == null) {
            cache = new long[]{input == null ? 0 : input, 0, 0};
        }
        ctx.usageTokens(cache[0], output == null ? 0 : output, cache[1], cache[2]);
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    // ------------------------------------------------------------------ 终态与计量

    /**
     * 出错候选归因 + 切换计数。switched 为 false 表示这是最后一个候选（不再切换）。
     */
    private void recordUpstreamFailure(ForwardContext ctx, String failedService, boolean switched) {
        if (usageMetrics != null) {
            usageMetrics.upstreamAttemptFailed(ctx.info.api(), ctx.info.model(), failedService);
            if (switched) {
                usageMetrics.retrySwitch(ctx.info.api(), ctx.info.model(), failedService);
            }
        }
    }

    /**
     * 每请求恰好一次的终态记账：指标 + 一行访问日志。
     * 调用方必须已通过 {@code finished} CAS 拿到唯一收口权（或尚未创建 ctx 的早退路径不经过这里）。
     */
    private void recordCompletion(ForwardContext ctx) {
        ctx.releaseBound();
        int status = ctx.finalStatus();
        if (usageMetrics != null) {
            usageMetrics.requestCompleted(ctx.info.api(), ctx.info.model(), ctx.info.keyHash(),
                    ctx.currentService(), ctx.upstreamModel(), status, ctx.durationMs(),
                    ctx.firstByteMs(), ctx.bytesOut.get(), ctx.promptTokens(), ctx.completionTokens(),
                    ctx.cacheWriteTokens(), ctx.cacheReadTokens());
        }
        LOGGER.info("access: api=" + ctx.info.api() + " model=" + ctx.info.model()
                + " key=" + (ctx.info.keyHash() == null ? "-" : ctx.info.keyHash())
                + " path=" + ctx.request.getRequestURI()
                + " status=" + status
                + " service=" + (ctx.currentService() == null ? UsageMetrics.GATEWAY_ROW : ctx.currentService())
                + " attempts=" + ctx.attempts()
                + " durationMs=" + ctx.durationMs()
                + " firstByteMs=" + (ctx.firstByteMs() == null ? "-" : ctx.firstByteMs())
                + " bytesOut=" + ctx.bytesOut.get()
                + " tokens=" + (ctx.promptTokens() == null ? "-" : ctx.promptTokens() + "/" + ctx.completionTokens()));
    }

    /**
     * 候选在"没有发出上游请求"时就被跳过（端点无映射 / 请求体语义不可转换）。
     * 跳过后继续下一个候选；一个可用的都没有时回 400——这是"请求无法被网关表达"，
     * 不是上游故障。
     */
    private void skipCandidate(ForwardContext ctx, List<RouteStrategy> candidates, int index,
                               int generation, ProviderConnection connection, ConversionException error) {
        if (!ctx.isCurrent(generation)) {
            return;
        }
        LOGGER.warn("Skip candidate " + candidates.get(index).provider() + ": " + error.getMessage());
        ctx.releaseAttempt(connection);
        if (index + 1 < candidates.size()) {
            attempt(ctx, candidates, index + 1);
        } else {
            writeFailure(ctx, 400, "请求无法适配到任何候选上游: " + error.getMessage());
        }
    }

    /**
     * 失败候选的收尾。connection 是<b>本尝试</b>绑定的连接：
     * 切换分支里显式释放（下一个尝试会绑定新的）；终态分支（responseStarted / 最后一个候选）
     * 由 recordCompletion 统一释放当前绑定。
     */
    private void failAttempt(ForwardContext ctx, List<RouteStrategy> candidates, int index,
                             int generation, boolean streaming, ProviderConnection connection, Throwable error) {
        if (!ctx.isCurrent(generation)) {
            return;
        }
        LOGGER.warn("Provider request failed: " + error);
        RouteStrategy failedRoute = candidates.get(index);
        if (ctx.responseStarted) {
            if (streaming) {
                try {
                    tech.smartboot.feat.core.server.HttpResponse response = ctx.request.getResponse();
                    byte[] frame = interruptionFrame(ctx.info.clientProtocol());
                    ctx.bytesOut.addAndGet(frame.length);
                    response.write(frame);
                    response.getOutputStream().flush();
                } catch (Throwable ignored) {
                    // The downstream may have disconnected while the error frame was written.
                }
            }
            // The downstream response has started; switching providers would corrupt it.
            finish(ctx);
            return;
        }
        recordUpstreamFailure(ctx, failedRoute.provider(), index + 1 < candidates.size());
        if (index + 1 < candidates.size()) {
            HttpRest failedRest = ctx.rest;
            ctx.releaseAttempt(connection);
            attempt(ctx, candidates, index + 1);
            closeRest(failedRest);
        } else {
            writeFailure(ctx, 502, "upstream request failed");
        }
    }

    /**
     * 流式中途上游中断时，按<b>客户端协议</b>补的异常终态帧。
     */
    private static byte[] interruptionFrame(String clientProtocol) {
        if (Protocol.isAnthropic(clientProtocol)) {
            JSONObject payload = new JSONObject();
            payload.put("type", "error");
            JSONObject error = new JSONObject();
            error.put("type", "api_error");
            error.put("message", "upstream interrupted");
            payload.put("error", error);
            return ("event: error\ndata: " + JSON.toJSONString(payload) + "\n\n").getBytes(UTF8);
        }
        JSONObject payload = new JSONObject();
        JSONObject error = new JSONObject();
        error.put("message", "upstream interrupted");
        payload.put("error", error);
        return ("data: " + JSON.toJSONString(payload) + "\n\n").getBytes(UTF8);
    }

    private void writeFailure(ForwardContext ctx, int status, String message) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        inflight.remove(ctx.request, ctx);
        closeRest(ctx.rest);
        ctx.gatewayStatus(status);
        try {
            recordCompletion(ctx);
        } finally {
            try {
                writeErrorResponse(ctx.request, status, message, ctx.info.clientProtocol());
            } catch (Throwable error) {
                LOGGER.warn("Unable to write gateway error response: " + error);
            } finally {
                ctx.future.complete(null);
            }
        }
    }

    private void finish(ForwardContext ctx) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        inflight.remove(ctx.request, ctx);
        closeRest(ctx.rest);
        try {
            recordCompletion(ctx);
        } catch (Throwable error) {
            LOGGER.warn("Unable to record completion: " + error);
        }
        try {
            ctx.request.getResponse().close();
        } catch (Throwable error) {
            LOGGER.warn("Unable to close downstream response: " + error);
        } finally {
            ctx.future.complete(null);
        }
    }

    /**
     * Called when the downstream connection closes. Closing the active HttpRest
     * cancels the in-flight upstream exchange; no response future is completed
     * for a connection that no longer exists.
     */
    public void onConnectionClosed(HttpEndpoint request) {
        ForwardContext ctx = inflight.remove(request);
        if (ctx == null) {
            return;
        }
        if (ctx.acquire()) {
            closeRest(ctx.restSnapshot());
            // 客户端不要答案了：终态记 499（nginx 同款约定），指标不留悬挂的 inFlight。
            // 即使响应已开始（如流式中途断连）也记 499——客户端没拿到完整答案。
            ctx.gatewayStatus(CLIENT_CLOSED);
            recordCompletion(ctx);
        }
    }

    /**
     * Cancels every in-flight upstream exchange. Used on process shutdown so
     * Provider clients are not closed while request state is still half-open.
     */
    public void cancelAllInflight() {
        List<ForwardContext> pending = new ArrayList<ForwardContext>(inflight.values());
        for (ForwardContext ctx : pending) {
            if (inflight.remove(ctx.request, ctx) && ctx.acquire()) {
                closeRest(ctx.restSnapshot());
                if (!ctx.responseStarted) {
                    try {
                        ctx.gatewayStatus(503);
                        writeErrorResponse(ctx.request, 503, "gateway shutting down", ctx.info.clientProtocol());
                    } catch (Throwable ignored) {
                        // Downstream may already be gone.
                    }
                }
                try {
                    recordCompletion(ctx);
                } catch (Throwable ignored) {
                    // Metrics must not block shutdown.
                }
                try {
                    ctx.future.complete(null);
                } catch (Throwable ignored) {
                    // Future may already be completed.
                }
            }
        }
    }

    /**
     * Bean shutdown: cancel upstream work before ProviderRegistry closes clients.
     */
    @PreDestroy
    public void destroy() {
        cancelAllInflight();
    }

    private static void closeRest(HttpRest rest) {
        if (rest == null) {
            return;
        }
        try {
            rest.close();
        } catch (Throwable ignored) {
            // Best-effort cancellation/cleanup.
        }
    }

    private void writeGatewayError(HttpRequest request, CompletableFuture<Void> future,
                                   int status, String message, String clientProtocol) {
        try {
            writeErrorResponse(request, status, message, clientProtocol);
        } finally {
            future.complete(null);
        }
    }

    /**
     * 网关自己写的错误响应。错误体按<b>客户端协议</b>的形状输出——
     * anthropic 客户端收到 OpenAI 形状会解析失败，反之亦然。
     */
    private static void writeErrorResponse(HttpRequest request, int status, String message, String clientProtocol) {
        tech.smartboot.feat.core.server.HttpResponse response = request.getResponse();
        try {
            byte[] bytes;
            if (Protocol.isAnthropic(clientProtocol)) {
                JSONObject error = new JSONObject();
                error.put("type", "api_error");
                error.put("message", message);
                JSONObject payload = new JSONObject();
                payload.put("type", "error");
                payload.put("error", error);
                bytes = payload.toJSONString().getBytes(UTF8);
            } else {
                bytes = ("{\"error\":{\"message\":" + JSON.toJSONString(message)
                        + ",\"type\":\"gateway_error\"}}").getBytes(UTF8);
            }
            String reason = status == 400 ? "Bad Request"
                    : status == 502 ? "Bad Gateway"
                    : status == 503 ? "Service Unavailable"
                    : "Gateway Error";
            response.setHttpStatus(status, reason);
            response.setHeader("Content-Type", "application/json;charset=utf-8");
            response.setContentLength(bytes.length);
            response.write(bytes);
        } catch (Throwable e) {
            LOGGER.warn("Unable to write gateway error response: " + e);
        } finally {
            response.close();
        }
    }
}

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
import tech.smartboot.ferry.metrics.RequestOutcome;
import tech.smartboot.ferry.metrics.UsageMetrics;
import tech.smartboot.ferry.protocol.Protocol;
import tech.smartboot.ferry.protocol.Responder;
import tech.smartboot.ferry.protocol.Wire;
import tech.smartboot.ferry.protocol.adapter.ConversionException;
import tech.smartboot.ferry.protocol.adapter.MessageConverter;
import tech.smartboot.ferry.protocol.adapter.StreamRelay;
import tech.smartboot.ferry.protocol.adapter.UsageJson;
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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Executes an ordered list of provider candidates. The execution layer owns retries,
 * response relay, cancellation and per-request cleanup; it does not decide routes.
 * <p>
 * 每次候选尝试的状态与回调收在 {@link CandidateAttempt}（内部类）：头回调决定
 * 切换还是收流，body 回调按流式（{@code streamBody}，StreamRelay 逐段翻译/旁路）
 * 或缓冲（{@code bufferBody}，收完再整体转换）两路走。跨协议的形状转换在
 * {@code protocol.adapter}（MessageConverter / UsageJson / Responder），本类只做编排。
 * <p>
 * Bean order is lower than {@code ProviderRegistry} so that on shutdown this layer
 * cancels in-flight work before upstream HttpClients are closed.
 * <p>
 * 计量与访问日志在这里收口：每个请求恰好一条终态记录（指标 + 一行访问日志），
 * 终态信息由 {@link ForwardContext} 承载、以 {@link RequestOutcome} 快照交给指标。
 */
@Bean(value = "forwarder", order = 50)
public final class Forwarder {
    private static final Logger LOGGER = LoggerFactory.getLogger(Forwarder.class);
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_RELAY_BODY = 16 * 1024 * 1024;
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

    /**
     * 推进到第 index 个候选。索引到尾 = 候选耗尽；候选缺失（配置换代窗口）跳过。
     */
    private void attempt(ForwardContext ctx, List<RouteStrategy> candidates, int index) {
        if (ctx.finished.get()) {
            return;
        }
        if (index >= candidates.size()) {
            writeFailure(ctx, 502, "all provider candidates failed");
            return;
        }

        RouteStrategy route = candidates.get(index);
        ProviderConnection connection = providerRegistry.connection(route.provider());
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
        final boolean cross = Wire.crossProtocol(ctx.info.clientProtocol(), upstreamProtocol);

        // 协议接线与请求体转换都可能明确失败（无对应端点 / 语义不可映射）——
        // 这类失败与上游无关：跳过该候选，全部不可用时回 400 说明原因。
        final String upstreamEndpoint;
        final JSONObject outgoing;
        try {
            upstreamEndpoint = Wire.upstreamEndpoint(ctx.info.clientProtocol(), ctx.info.clientEndpoint(), upstreamProtocol);
            outgoing = outgoingPayload(ctx, ctx.info, route, cross);
        } catch (ConversionException e) {
            skipCandidate(ctx, candidates, index, generation, connection, e);
            return;
        } catch (IllegalArgumentException e) {
            // Wire 的端点无映射：与语义不可转换同等待遇
            skipCandidate(ctx, candidates, index, generation, connection, new ConversionException(e.getMessage()));
            return;
        }

        new CandidateAttempt(ctx, candidates, index, generation, connection, streaming, cross)
                .submit(upstreamEndpoint, outgoing);
    }

    /**
     * 一次候选尝试的全部回调状态。持有它的是 Feat HttpClient 的回调闭包——
     * 响应在 IO 线程上随时到达，这里的每个字段都活在请求的 generation 里：
     * {@link #onResponseHeader} 先到（可切换），之后 body 分流
     * （流式 {@link #streamBody} / 缓冲 {@link #bufferBody}），异常统一走 {@link #fail}。
     */
    private final class CandidateAttempt {
        final ForwardContext ctx;
        final List<RouteStrategy> candidates;
        final int index;
        final RouteStrategy route;
        final ProviderConnection connection;
        final int generation;
        final boolean streaming;
        /** 跨协议（请求体已转换，响应体也要转换）。 */
        final boolean cross;
        /** 流式方向的事件翻译器（非流式为 null）。 */
        final StreamRelay relay;
        /** 非流式方向的响应体缓冲（流式为 null）。 */
        final ByteArrayOutputStream buffered;
        /** 响应头是否已写给客户端（每个请求至多一次；写头即算响应开始）。 */
        final AtomicBoolean responseHeadersPrepared = new AtomicBoolean();

        CandidateAttempt(ForwardContext ctx, List<RouteStrategy> candidates, int index,
                         int generation, ProviderConnection connection, boolean streaming, boolean cross) {
            this.ctx = ctx;
            this.candidates = candidates;
            this.index = index;
            this.route = candidates.get(index);
            this.connection = connection;
            this.generation = generation;
            this.streaming = streaming;
            this.cross = cross;
            this.relay = streaming
                    ? StreamRelay.create(ctx.info.clientProtocol(),
                            connection.service().protocol(), ctx.info.model())
                    : null;
            this.buffered = streaming ? null : new ByteArrayOutputStream(1024);
        }

        void submit(String upstreamEndpoint, JSONObject outgoing) {
            HttpRest rest = null;
            try {
                HttpPost post = connection.client(upstreamEndpoint);
                rest = post.postJson(outgoing)
                        .onResponseHeader(this::onResponseHeader)
                        .onResponseBody(this::onBody)
                        .onFailure(this::fail);
                if (!ctx.attachRest(generation, rest) || !ctx.isCurrent(generation)) {
                    closeRest(rest);
                    ctx.releaseAttempt(connection);
                    return;
                }
                rest.submit();
            } catch (Throwable error) {
                if (rest != null) {
                    closeRest(rest);
                }
                fail(error);
            }
        }

        /**
         * 上游响应头到达：可重试状态码（且后面还有候选）→ 记账 + 释放连接 + 切换；
         * 否则进入 body 阶段（最后一个候选的错误响应原样透传，不需要状态追踪）。
         */
        void onResponseHeader(HttpResponse response) {
            if (!ctx.isCurrent(generation)) {
                return;
            }
            int status = response.statusCode();
            if (retryableStatus(status) && index + 1 < candidates.size()) {
                LOGGER.info("Upstream " + route.provider() + " returned " + status + "; trying next candidate");
                recordUpstreamFailure(ctx, route.provider(), true);
                ctx.releaseAttempt(connection);
                HttpRest current = ctx.restSnapshot();
                attempt(ctx, candidates, index + 1);
                closeRest(current);
            }
        }

        void onBody(HttpResponse response, byte[] bytes, boolean end) {
            if (!ctx.isCurrent(generation)) {
                return;
            }
            try {
                if (streaming && response.statusCode() >= 200 && response.statusCode() < 300) {
                    streamBody(response, bytes, end);
                } else {
                    bufferBody(response, bytes, end);
                }
            } catch (Throwable error) {
                fail(error);
            }
        }

        // ------------------------------------------------------------------ 流式

        /**
         * 流式 body：逐段过 {@link StreamRelay}（透传方向旁路解析、转换方向逐事件翻译），
         * 翻译产物立即写给客户端（首个字节前补响应头）；结束时补尾帧与 usage，
         * 然后 {@link Forwarder#finish} 收口。
         */
        private void streamBody(HttpResponse response, byte[] bytes, boolean end) throws IOException {
            if (bytes != null && bytes.length > 0) {
                byte[] out = relay.accept(bytes);
                prepareDownstream(response);
                // A write attempt may commit the response even when it throws.
                ctx.responseStarted = true;
                if (out.length > 0) {
                    writeDownstream(out);
                }
            }
            if (end) {
                prepareDownstream(response);
                byte[] tail = relay.finish();
                if (tail.length > 0) {
                    ctx.responseStarted = true;
                    writeDownstream(tail);
                }
                long[] usage = relay.usage();
                if (usage != null) {
                    ctx.usageTokens(usage[0], usage[1], usage[2], usage[3]);
                }
                finish(ctx);
            }
        }

        // ------------------------------------------------------------------ 缓冲

        /**
         * 非流式 body：整包缓冲（上限 {@code MAX_RELAY_BODY}），收完提取 usage、
         * （跨协议时）整体转换，再一次性写给客户端。错误响应与流式分叉——
         * 状态码非 2xx 的"流式"请求也走这里（错误体没有事件流语义）。
         */
        private void bufferBody(HttpResponse response, byte[] bytes, boolean end) throws IOException {
            if (bytes != null && bytes.length > 0) {
                if (buffered.size() + bytes.length > MAX_RELAY_BODY) {
                    throw new IOException("upstream response exceeds " + MAX_RELAY_BODY + " bytes");
                }
                buffered.write(bytes);
            }
            if (!end) {
                return;
            }
            byte[] body = buffered.toByteArray();
            // usage 从上游原始响应提取（UsageJson 兼容两种协议字段名），
            // 必须在跨协议转换之前做：转换后的 body 不再是上游原生形状
            long[] usage = UsageJson.parse(body);
            if (usage != null) {
                ctx.usageTokens(usage[0], usage[1], usage[2], usage[3]);
            }
            if (cross) {
                body = MessageConverter.convertResponse(ctx.info.model(), connection.service().protocol(),
                        body, response.statusCode());
            }
            prepareDownstream(response);
            if (body.length > 0) {
                ctx.responseStarted = true;
                writeDownstream(body);
            }
            finish(ctx);
        }

        // ------------------------------------------------------------------ 共用

        /**
         * 响应头写给客户端（每个请求至多一次）。同时登记终态状态码与首字时间。
         */
        private void prepareDownstream(HttpResponse response) {
            if (!responseHeadersPrepared.compareAndSet(false, true)) {
                return;
            }
            ctx.responseSubmitted(response.statusCode());
            tech.smartboot.feat.core.server.HttpResponse downstream = ctx.request.getResponse();
            downstream.setHttpStatus(response.statusCode(),
                    response.getReasonPhrase() == null ? "Upstream" : response.getReasonPhrase());
            Set<String> excluded = new HashSet<String>(HOP_BY_HOP);
            excluded.add(STRIP_AFTER_UPSTREAM_DECOMPRESSION);
            // RFC 9110: Connection may nominate additional hop-by-hop fields.
            String connection = response.getHeader("Connection");
            if (connection != null) {
                for (String token : connection.split(",")) {
                    String header = token.trim().toLowerCase(Locale.ROOT);
                    if (!header.isEmpty()) {
                        excluded.add(header);
                    }
                }
            }
            Collection<String> names = response.getHeaderNames();
            for (String name : names) {
                if (name == null || excluded.contains(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                Collection<String> values = response.getHeaders(name);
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

        /**
         * 每个写出动作：计入字节数并 flush（流式分段的实时性靠它）。
         */
        private void writeDownstream(byte[] bytes) throws IOException {
            ctx.bytesOut.addAndGet(bytes.length);
            ctx.request.getResponse().write(bytes);
            ctx.request.getResponse().getOutputStream().flush();
        }

        /**
         * 本候选的失败收尾（网络错误 / 转换错误 / 写出失败），按
         * {@link Forwarder#failAttempt} 的语义处理（响应已开始则补中断帧后收口，
         * 否则切换下一候选或 502）。
         */
        void fail(Throwable error) {
            if (!ctx.isCurrent(generation)) {
                return;
            }
            LOGGER.warn("Provider request failed: " + error);
            if (ctx.responseStarted) {
                if (streaming) {
                    try {
                        writeDownstream(Responder.interruptionFrame(ctx.info.clientProtocol()));
                    } catch (Throwable ignored) {
                        // The downstream may have disconnected while the error frame was written.
                    }
                }
                // The downstream response has started; switching providers would corrupt it.
                finish(ctx);
                return;
            }
            recordUpstreamFailure(ctx, route.provider(), index + 1 < candidates.size());
            if (index + 1 < candidates.size()) {
                HttpRest failedRest = ctx.restSnapshot();
                ctx.releaseAttempt(connection);
                attempt(ctx, candidates, index + 1);
                closeRest(failedRest);
            } else {
                writeFailure(ctx, 502, "upstream request failed");
            }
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
        RequestOutcome outcome = new RequestOutcome(ctx.info.api(), ctx.info.model(), ctx.info.keyHash(),
                ctx.currentService(), ctx.upstreamModel(), ctx.finalStatus(), ctx.durationMs(),
                ctx.firstByteMs(), ctx.bytesOut.get(), ctx.promptTokens(), ctx.completionTokens(),
                ctx.cacheWriteTokens(), ctx.cacheReadTokens());
        if (usageMetrics != null) {
            usageMetrics.requestCompleted(outcome);
        }
        LOGGER.info("access: api=" + outcome.api + " model=" + outcome.model
                + " key=" + (outcome.keyHash == null ? "-" : outcome.keyHash)
                + " path=" + ctx.request.getRequestURI()
                + " status=" + outcome.status
                + " service=" + (outcome.service == null ? UsageMetrics.GATEWAY_ROW : outcome.service)
                + " attempts=" + ctx.attempts()
                + " durationMs=" + outcome.durationMs
                + " firstByteMs=" + (outcome.firstByteMs == null ? "-" : outcome.firstByteMs)
                + " bytesOut=" + outcome.bytesOut
                + " tokens=" + (outcome.promptTokens == null ? "-" : outcome.promptTokens + "/" + outcome.completionTokens));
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
                Responder.gatewayError(ctx.request, ctx.info.clientProtocol(), status, message);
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
                        Responder.gatewayError(ctx.request, ctx.info.clientProtocol(), 503, "gateway shutting down");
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
            Responder.gatewayError(request, clientProtocol, status, message);
        } finally {
            future.complete(null);
        }
    }
}

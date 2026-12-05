/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.controller.forward;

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
import tech.smartboot.ferry.core.config.RouteStrategy;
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
 * Bean order is lower than {@code ProviderRegistry} so that on shutdown this layer
 * cancels in-flight work before upstream HttpClients are closed.
 */
@Bean(value = "forwarder", order = 50)
public final class Forwarder {
    private static final Logger LOGGER = LoggerFactory.getLogger(Forwarder.class);
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_RELAY_BODY = 16 * 1024 * 1024;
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

    private final Map<HttpRequest, ForwardContext> inflight =
            new ConcurrentHashMap<HttpRequest, ForwardContext>();

    public void setProviderRegistry(ProviderRegistry providerRegistry) {
        this.providerRegistry = providerRegistry;
    }

    /**
     * Executes the ordered provider candidates for this request.
     *
     * @param endpoint upstream endpoint path relative to the provider base-url,
     *                 e.g. {@code /chat/completions} (see {@code ProviderConnection} constants)
     */
    public void forward(HttpRequest request, CompletableFuture<Void> future,
                        List<RouteStrategy> candidates, JSONObject payload, String endpoint) {
        if (providerRegistry == null || !providerRegistry.isReady()) {
            writeGatewayError(request, future, 503, "gateway not ready");
            return;
        }
        if (candidates == null || candidates.isEmpty()) {
            writeGatewayError(request, future, 502, "no provider candidates");
            return;
        }
        ForwardContext forwardContext = new ForwardContext(request, payload, future);
        inflight.put(request, forwardContext);
        try {
            attempt(forwardContext, candidates, 0, endpoint);
        } catch (Throwable error) {
            writeFailure(forwardContext, 502, "unable to start provider request");
        }
    }

    private void attempt(final ForwardContext ctx, final List<RouteStrategy> candidates, final int index,
                         final String endpoint) {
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
            attempt(ctx, candidates, index + 1, endpoint);
            return;
        }

        final int generation = ctx.nextGeneration();
        final boolean streaming = Boolean.TRUE.equals(ctx.payload.getBoolean("stream"));
        final ByteArrayOutputStream buffered = new ByteArrayOutputStream(1024);
        final SseCompletionDetector sseCompletion = streaming ? new SseCompletionDetector() : null;
        final java.util.concurrent.atomic.AtomicBoolean responseHeadersPrepared =
                new java.util.concurrent.atomic.AtomicBoolean();
        HttpRest rest = null;
        try {
            final HttpPost post = connection.client(endpoint);
            final JSONObject outgoing = JSON.parseObject(ctx.payload.toJSONString());
            String upstreamModel = route.upstreamModel();
            if (upstreamModel == null || upstreamModel.trim().isEmpty()) {
                upstreamModel = ctx.payload.getString("model");
            }
            outgoing.put("model", upstreamModel);
            rest = post.postJson(outgoing)
                    .onResponseHeader(response -> {
                        if (!ctx.isCurrent(generation)) {
                            return;
                        }
                        int status = response.statusCode();
                        if (retryableStatus(status) && index + 1 < candidates.size()) {
                            LOGGER.info("Upstream " + route.provider() + " returned " + status
                                    + "; trying next candidate");
                            attempt(ctx, candidates, index + 1, endpoint);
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
                                    sseCompletion.accept(bytes);
                                    if (responseHeadersPrepared.compareAndSet(false, true)) {
                                        prepareDownstreamResponse(ctx, response);
                                    }
                                    // A write attempt may commit the response even when it throws.
                                    ctx.responseStarted = true;
                                    ctx.request.getResponse().write(bytes);
                                    ctx.request.getResponse().getOutputStream().flush();
                                }
                                if (end) {
                                    if (responseHeadersPrepared.compareAndSet(false, true)) {
                                        prepareDownstreamResponse(ctx, response);
                                    }
                                    if (!sseCompletion.isComplete()) {
                                        ctx.responseStarted = true;
                                        ctx.request.getResponse().write(("data: {\"error\":{\"message\":"
                                                + JSON.toJSONString("upstream stream ended before [DONE]")
                                                + "}}\n\n").getBytes(UTF8));
                                        ctx.request.getResponse().getOutputStream().flush();
                                    }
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
                                if (responseHeadersPrepared.compareAndSet(false, true)) {
                                    prepareDownstreamResponse(ctx, response);
                                }
                                tech.smartboot.feat.core.server.HttpResponse downstream = ctx.request.getResponse();
                                byte[] body = buffered.toByteArray();
                                if (body.length > 0) {
                                    ctx.responseStarted = true;
                                    downstream.write(body);
                                }
                                finish(ctx);
                            }
                        } catch (Throwable error) {
                            failAttempt(ctx, candidates, index, generation, streaming, endpoint, error);
                        }
                    })
                    .onFailure(error -> failAttempt(ctx, candidates, index, generation, streaming, endpoint, error));

            if (!ctx.attachRest(generation, rest)) {
                closeRest(rest);
                return;
            }
            if (!ctx.isCurrent(generation)) {
                closeRest(rest);
                return;
            }
            rest.submit();
        } catch (Throwable error) {
            if (rest != null) {
                closeRest(rest);
            }
            failAttempt(ctx, candidates, index, generation, streaming, endpoint, error);
        }
    }

    /**
     * Detects the OpenAI Chat Completions terminal event without parsing or changing
     * the bytes relayed to the client. SSE lines may be split across network chunks.
     */
    private static final class SseCompletionDetector {
        private final StringBuilder line = new StringBuilder(16);
        private boolean overflow;
        private boolean complete;

        void accept(byte[] bytes) {
            if (complete) {
                return;
            }
            for (byte value : bytes) {
                if (value == '\n') {
                    if (!overflow) {
                        String current = line.toString();
                        if (current.endsWith("\r")) {
                            current = current.substring(0, current.length() - 1);
                        }
                        if (current.startsWith("data:")
                                && "[DONE]".equals(current.substring(5).trim())) {
                            complete = true;
                        }
                    }
                    line.setLength(0);
                    overflow = false;
                } else if (line.length() < 32) {
                    line.append((char) (value & 0xff));
                } else {
                    overflow = true;
                }
            }
        }

        boolean isComplete() {
            return complete;
        }
    }

    /**
     * Retry only transient upstream statuses. Authentication, malformed requests
     * and unsupported endpoints are not repaired by sending the same request elsewhere.
     */
    private static boolean retryableStatus(int status) {
        return status == 408 || status == 429 || (status >= 500 && status < 600);
    }

    private static void prepareDownstreamResponse(ForwardContext ctx, HttpResponse upstream) {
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

    private void failAttempt(ForwardContext ctx, List<RouteStrategy> candidates, int index,
                             int generation, boolean streaming, String endpoint, Throwable error) {
        if (!ctx.isCurrent(generation)) {
            return;
        }
        LOGGER.warn("Provider request failed: " + error);
        if (ctx.responseStarted) {
            if (streaming) {
                try {
                    tech.smartboot.feat.core.server.HttpResponse response = ctx.request.getResponse();
                    response.write("data: {\"error\":{\"message\":\"upstream interrupted\"}}\n\n".getBytes(UTF8));
                    response.getOutputStream().flush();
                } catch (Throwable ignored) {
                    // The downstream may have disconnected while the error frame was written.
                }
            }
            // The downstream response has started; switching providers would corrupt it.
            finish(ctx);
            return;
        }
        if (index + 1 < candidates.size()) {
            HttpRest failedRest = ctx.rest;
            attempt(ctx, candidates, index + 1, endpoint);
            closeRest(failedRest);
        } else {
            writeFailure(ctx, 502, "upstream request failed");
        }
    }

    private void writeFailure(ForwardContext ctx, int status, String message) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        inflight.remove(ctx.request, ctx);
        closeRest(ctx.rest);
        try {
            writeErrorResponse(ctx.request, status, message);
        } finally {
            ctx.future.complete(null);
        }
    }

    private void finish(ForwardContext ctx) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        inflight.remove(ctx.request, ctx);
        closeRest(ctx.rest);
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
        closeRest(ctx.cancel());
    }

    /**
     * Cancels every in-flight upstream exchange. Used on process shutdown so
     * Provider clients are not closed while request state is still half-open.
     */
    public void cancelAllInflight() {
        List<ForwardContext> pending = new ArrayList<ForwardContext>(inflight.values());
        for (ForwardContext ctx : pending) {
            if (inflight.remove(ctx.request, ctx)) {
                HttpRest rest = ctx.cancel();
                closeRest(rest);
                if (!ctx.responseStarted) {
                    try {
                        writeErrorResponse(ctx.request, 503, "gateway shutting down");
                    } catch (Throwable ignored) {
                        // Downstream may already be gone.
                    }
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
                                   int status, String message) {
        try {
            writeErrorResponse(request, status, message);
        } finally {
            future.complete(null);
        }
    }

    private void writeErrorResponse(HttpRequest request, int status, String message) {
        tech.smartboot.feat.core.server.HttpResponse response = request.getResponse();
        try {
            byte[] body = ("{\"error\":{\"message\":" + JSON.toJSONString(message)
                    + ",\"type\":\"gateway_error\"}}").getBytes(UTF8);
            String reason = status == 502 ? "Bad Gateway"
                    : status == 503 ? "Service Unavailable"
                    : "Gateway Error";
            response.setHttpStatus(status, reason);
            response.setHeader("Content-Type", "application/json;charset=utf-8");
            response.setContentLength(body.length);
            response.write(body);
        } catch (Throwable e) {
            LOGGER.warn("Unable to write gateway error response: " + e);
        } finally {
            response.close();
        }
    }
}

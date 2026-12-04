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
import tech.smartboot.feat.core.client.HttpPost;
import tech.smartboot.feat.core.client.HttpRest;
import tech.smartboot.feat.core.client.HttpResponse;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.ferry.core.route.RouteCandidate;
import tech.smartboot.ferry.core.route.RoutePlan;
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
 * Executes an already-resolved route plan. The execution layer owns retries,
 * response relay, cancellation and per-request cleanup; it does not decide routes.
 */
@Bean("forwarder")
public final class Forwarder {
    private static final Logger LOGGER = LoggerFactory.getLogger(Forwarder.class);
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_RELAY_BODY = 16 * 1024 * 1024;
    private static final Set<String> HOP_BY_HOP = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList("connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
                    "proxy-connection", "te", "trailer", "transfer-encoding", "upgrade", "content-length")));

    @Autowired
    private ProviderRegistry serviceRegistry;

    private final Map<HttpRequest, ForwardContext> inflight =
            new ConcurrentHashMap<HttpRequest, ForwardContext>();

    public void setServiceRegistry(ProviderRegistry serviceRegistry) {
        this.serviceRegistry = serviceRegistry;
    }

    /**
     * Copies the immutable route plan candidates into request-local execution state.
     */
    public void forward(Context ctx, CompletableFuture<Void> future,
                        RoutePlan plan, JSONObject payload) {
        if (plan == null || plan.isEmpty()) {
            writeGatewayError(ctx.Request, future, 502, "no provider candidates");
            return;
        }
        ForwardContext forwardContext = new ForwardContext(ctx, payload, future);
        inflight.put(ctx.Request, forwardContext);
        attempt(forwardContext, new ArrayList<RouteCandidate>(plan.candidates()), 0);
    }

    private void attempt(final ForwardContext ctx, final List<RouteCandidate> candidates, final int index) {
        if (ctx.finished.get()) {
            return;
        }
        if (index >= candidates.size()) {
            writeFailure(ctx, 502, "all provider candidates failed");
            return;
        }

        final RouteCandidate route = candidates.get(index);
        final ProviderConnection connection = serviceRegistry.connection(route.provider());
        if (connection == null) {
            attempt(ctx, candidates, index + 1);
            return;
        }

        final int generation = ctx.nextGeneration();
        final boolean streaming = Boolean.TRUE.equals(ctx.payload.getBoolean("stream"));
        final ByteArrayOutputStream buffered = new ByteArrayOutputStream(1024);
        final java.util.concurrent.atomic.AtomicBoolean responseHeadersPrepared =
                new java.util.concurrent.atomic.AtomicBoolean();
        final HttpPost post = connection.client();
        final JSONObject outgoing = JSON.parseObject(ctx.payload.toJSONString());
        String upstreamModel = route.upstreamModel();
        if (upstreamModel == null || upstreamModel.trim().isEmpty()) {
            upstreamModel = ctx.payload.getString("model");
        }
        outgoing.put("model", upstreamModel);
        HttpRest rest = post.postJson(outgoing)
                .onResponseHeader(response -> {
                    if (!ctx.isCurrent(generation)) {
                        return;
                    }
                    int status = response.statusCode();
                    if (retryableStatus(status) && index + 1 < candidates.size()) {
                        // Starting the next generation invalidates all callbacks from this attempt.
                        attempt(ctx, candidates, index + 1);
                        post.close();
                        return;
                    }
                })
                .onResponseBody((response, bytes, end) -> {
                    if (!ctx.isCurrent(generation)) {
                        return;
                    }
                    try {
                        if (streaming && response.statusCode() >= 200 && response.statusCode() < 300) {
                            if (bytes != null && bytes.length > 0) {
                                if (responseHeadersPrepared.compareAndSet(false, true)) {
                                    prepareDownstreamResponse(ctx, response);
                                }
                                // Once a downstream write is attempted, never retry another provider:
                                // the response may already have committed even if write/flush throws.
                                ctx.responseStarted = true;
                                ctx.ctx.Request.getResponse().write(bytes);
                                ctx.ctx.Request.getResponse().getOutputStream().flush();
                            }
                            if (end) {
                                if (responseHeadersPrepared.compareAndSet(false, true)) {
                                    prepareDownstreamResponse(ctx, response);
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
                            tech.smartboot.feat.core.server.HttpResponse downstream = ctx.ctx.Request.getResponse();
                            byte[] body = buffered.toByteArray();
                            if (body.length > 0) {
                                ctx.responseStarted = true;
                                downstream.write(body);
                            }
                            finish(ctx);
                        }
                    } catch (Throwable e) {
                        failAttempt(ctx, candidates, index, generation, streaming, e);
                    }
                })
                .onFailure(error -> failAttempt(ctx, candidates, index, generation, streaming, error));
        ctx.rest = rest;
        rest.submit();
    }

    /**
     * Retry only transient upstream statuses. Authentication, malformed requests
     * and unsupported endpoints are not repaired by sending the same request elsewhere.
     */
    private static boolean retryableStatus(int status) {
        return status == 408 || status == 429 || (status >= 500 && status < 600);
    }

    private static void prepareDownstreamResponse(ForwardContext ctx, HttpResponse upstream) {
        tech.smartboot.feat.core.server.HttpResponse downstream = ctx.ctx.Request.getResponse();
        downstream.setHttpStatus(upstream.statusCode(),
                upstream.getReasonPhrase() == null ? "Upstream" : upstream.getReasonPhrase());
        Set<String> excluded = new HashSet<String>(HOP_BY_HOP);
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

    private void failAttempt(ForwardContext ctx, List<RouteCandidate> candidates, int index,
                             int generation, boolean streaming, Throwable error) {
        if (!ctx.isCurrent(generation)) {
            return;
        }
        LOGGER.warn("Provider request failed: " + error);
        if (ctx.responseStarted) {
            if (streaming) {
                try {
                    tech.smartboot.feat.core.server.HttpResponse response = ctx.ctx.Request.getResponse();
                    response.write("data: {\"error\":{\"message\":\"upstream interrupted\"}}\n\n".getBytes(UTF8));
                } catch (IOException ignored) {
                    // The downstream may have disconnected while the error frame was written.
                }
            }
            // The downstream response has started; switching providers would corrupt it.
            finish(ctx);
            return;
        }
        if (index + 1 < candidates.size()) {
            attempt(ctx, candidates, index + 1);
        } else {
            writeFailure(ctx, 502, "upstream request failed");
        }
    }

    private void writeFailure(ForwardContext ctx, int status, String message) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        inflight.remove(ctx.ctx.Request, ctx);
        HttpRest activeRest = ctx.rest;
        if (activeRest != null) {
            try {
                activeRest.close();
            } catch (Throwable ignored) {
                // The upstream may already have closed.
            }
        }
        tech.smartboot.feat.core.server.HttpResponse response = ctx.ctx.Request.getResponse();
        try {
            byte[] body = ("{\"error\":{\"message\":" + JSON.toJSONString(message)
                    + ",\"type\":\"gateway_error\"}}").getBytes(UTF8);
            response.setHttpStatus(status, status == 502 ? "Bad Gateway" : "Gateway Error");
            response.setHeader("Content-Type", "application/json;charset=utf-8");
            response.setContentLength(body.length);
            response.write(body);
        } catch (IOException e) {
            LOGGER.warn("Unable to write gateway error response: " + e);
        } finally {
            response.close();
            ctx.future.complete(null);
        }
    }

    private void finish(ForwardContext ctx) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        inflight.remove(ctx.ctx.Request, ctx);
        ctx.ctx.Request.getResponse().close();
        ctx.future.complete(null);
    }

    /**
     * Called when the downstream connection closes. Closing the active HttpRest
     * cancels the in-flight upstream exchange; no response future is completed
     * for a connection that no longer exists.
     */
    public void onConnectionClosed(HttpEndpoint request) {
        ForwardContext ctx = inflight.remove(request);
        if (ctx == null || !ctx.finished.compareAndSet(false, true)) {
            return;
        }
        HttpRest rest = ctx.rest;
        if (rest != null) {
            try {
                rest.close();
            } catch (Throwable ignored) {
                // Best-effort cancellation.
            }
        }
    }

    private void writeGatewayError(HttpRequest request, CompletableFuture<Void> future,
                                   int status, String message) {
        tech.smartboot.feat.core.server.HttpResponse response = request.getResponse();
        try {
            byte[] body = ("{\"error\":{\"message\":" + JSON.toJSONString(message)
                    + ",\"type\":\"gateway_error\"}}").getBytes(UTF8);
            response.setHttpStatus(status, "Bad Gateway");
            response.setHeader("Content-Type", "application/json;charset=utf-8");
            response.setContentLength(body.length);
            response.write(body);
        } catch (IOException e) {
            LOGGER.warn("Unable to write gateway error response: " + e);
        } finally {
            response.close();
            future.complete(null);
        }
    }
}

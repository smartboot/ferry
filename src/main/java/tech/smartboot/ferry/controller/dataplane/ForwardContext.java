/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.controller.dataplane;

import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.core.client.HttpRest;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.ferry.upstream.UpstreamClient;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Mutable state belonging to exactly one downstream request.
 * <p>
 * 前五个 final 字段是请求级元信息，由入口层（DataPlaneController）产生、构造后不变：
 * <ul>
 *   <li>归因维度：{@code api} 入口名、{@code model} 公开模型名、{@code keyHash} 消费者指纹；</li>
 *   <li>协议维度：{@code clientProtocol} 入口协议 + {@code clientEndpoint} 客户端端点——
 *       转发层按候选的上游协议逐个接线（同协议透传 / 跨协议适配）。</li>
 * </ul>
 * 其余为转发状态机，另承载计量与访问日志需要的终态信息（状态码、最终 service、
 * 首字延迟、字节数、token），在 {@code finish/writeFailure} 收口时一次性读走。
 */
public final class ForwardContext {
    final HttpRequest request;
    final JSONObject payload;
    final CompletableFuture<Void> future;
    final String api;
    final String model;
    /** 消费者归因指纹（入口启用鉴权才有；hash 过的 key，拿不回原文）。 */
    final String keyHash;
    final String clientProtocol;
    final String clientEndpoint;
    final long startedNanos;
    final AtomicBoolean finished = new AtomicBoolean();
    private final AtomicInteger generation = new AtomicInteger();
    /** 响应字节累计（写多少给客户端记多少）。 */
    final AtomicLong bytesOut = new AtomicLong();
    volatile HttpRest rest;
    volatile boolean responseStarted;
    /** 首字节时间戳（首个响应字节提交给客户端时记一次，nanos；0 = 尚未发生）。 */
    private volatile long firstByteNanos;
    /** 客户端最终收到的状态码；0 = 上游响应头还没到。 */
    private volatile int finalStatus;
    /** 终态 service（当前候选名）；null = 一个候选都没连上。 */
    private volatile String currentService;
    /**
     * 当前候选尝试绑定的上游连接（持有着它的在途计数）。绑定/释放都在本对象锁内串行，
     * 保证每次 acquire 恰好配对一次 release——热更新退役连接靠它安全排干。
     */
    private UpstreamClient boundConnection;
    /**
     * 终态 token（解析到 usage 时设置；null = 无 usage）。四元组口径
     * {@code [总输入, 输出, 缓存写入, 缓存读取]}，与 StreamRelay 一致——
     * 总输入含缓存读取部分（成本估算按缓存价细分）。
     */
    private volatile long[] tokens;
    /** 跨协议请求体转换缓存（按上游模型名；见 {@link #convertedPayload}）。 */
    private final Map<String, JSONObject> convertedPayloads = new HashMap<String, JSONObject>();

    public ForwardContext(HttpRequest request, JSONObject payload, CompletableFuture<Void> future,
                          String api, String model, String keyHash,
                          String clientProtocol, String clientEndpoint, long startedNanos) {
        this.request = request;
        this.payload = payload;
        this.future = future;
        this.api = api;
        this.model = model;
        this.keyHash = keyHash;
        this.clientProtocol = clientProtocol;
        this.clientEndpoint = clientEndpoint;
        this.startedNanos = startedNanos;
    }

    int nextGeneration() {
        responseStarted = false;
        return generation.incrementAndGet();
    }

    synchronized boolean attachRest(int value, HttpRest activeRest) {
        if (!isCurrent(value)) {
            return false;
        }
        rest = activeRest;
        return true;
    }

    /**
     * 拿走终态收口权（true = 本次调用方负责记账，之后任何路径都不会再记），
     * 与 {@link #finished} 的 CAS 等价，只是把"归属权"说清楚了。
     */
    synchronized boolean acquire() {
        return finished.compareAndSet(false, true);
    }

    /** 当前在途 rest 的快照（可能为 null：还没挂上或已被收走）。 */
    synchronized HttpRest restSnapshot() {
        return rest;
    }

    boolean isCurrent(int value) {
        return generation.get() == value && !finished.get();
    }

    /**
     * 候选尝试登记：归因当前 service（终态归属），并持有连接的在途计数。
     * 返回 false = 请求已终态（不要再往下走；这次调用没有 acquire，无需清理）。
     */
    synchronized boolean bindAttempt(UpstreamClient connection) {
        if (finished.get()) {
            return false;
        }
        if (!connection.acquire()) {
            return false;
        }
        this.boundConnection = connection;
        return true;
    }

    /**
     * 释放当前绑定的连接计数（换候选 / 尝试早夭时调用）。expected 是本次尝试的连接：
     * 若 ctx 里绑定的已是别的（说明本连接已通过其他路径释放），本次调用是空操作——
     * 这是"每次 acquire 恰好一次 release"不破的关键。
     */
    synchronized void releaseAttempt(UpstreamClient expected) {
        if (boundConnection == expected) {
            boundConnection = null;
            expected.release();
        }
    }

    /**
     * 释放任何仍在绑定的连接计数（终态收口时调用，只可能有一个）。
     */
    synchronized void releaseBound() {
        UpstreamClient current = boundConnection;
        if (current != null) {
            boundConnection = null;
            current.release();
        }
    }

    /**
     * 跨协议请求体的转换缓存（按上游模型名）。同名上游模型的多个候选共享一次转换；
     * 返回的对象<b>只读</b>——转发层只做序列化，不改它。
     */
    synchronized JSONObject convertedPayload(String upstreamModel,
                                             java.util.function.Function<String, JSONObject> converter) {
        String key = upstreamModel;
        JSONObject cached = convertedPayloads.get(key);
        if (cached == null) {
            cached = converter.apply(key);
            convertedPayloads.put(key, cached);
        }
        return cached;
    }

    /**
     * 候选尝试登记：归因当前 service 与该候选的上游模型名（终态归属与
     * 成本估算维度——单价按供应商 × 上游模型计）。
     */
    void attemptService(String service, String upstreamModel) {
        this.currentService = service;
        this.upstreamModel = upstreamModel;
    }

    /** 当前候选发往上游的模型名（透传候选 = 公开模型名）。 */
    private volatile String upstreamModel;

    /**
     * 上游响应头提交给客户端前登记终态状态码与首字时间（只记一次）。
     */
    void responseSubmitted(int status) {
        if (finalStatus == 0) {
            finalStatus = status;
            firstByteNanos = System.nanoTime();
        } else {
            finalStatus = status;
        }
    }

    /**
     * 终态状态码兜底（网关自己写错误响应的路径，不经过上游响应头）。
     */
    void gatewayStatus(int status) {
        finalStatus = status;
    }

    /**
     * 登记解析到的 usage（prompt, completion）——无缓存细分时的兼容口径。
     */
    void usageTokens(long promptTokens, long completionTokens) {
        this.tokens = new long[]{promptTokens, completionTokens, 0, 0};
    }

    /**
     * 登记解析到的 usage 四元组：总输入（含缓存读取）、输出、缓存写入、缓存读取。
     */
    void usageTokens(long totalInput, long output, long cacheWrite, long cacheRead) {
        this.tokens = new long[]{totalInput, output, cacheWrite, cacheRead};
    }

    long durationMs() {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    /**
     * 候选尝试次数（含终态那次）。
     */
    int attempts() {
        return generation.get();
    }

    Long firstByteMs() {
        long value = firstByteNanos;
        return value == 0 ? null : (value - startedNanos) / 1_000_000L;
    }

    int finalStatus() {
        return finalStatus;
    }

    String currentService() {
        return currentService;
    }

    String upstreamModel() {
        return upstreamModel;
    }

    Long promptTokens() {
        return tokens == null ? null : tokens[0];
    }

    Long completionTokens() {
        return tokens == null ? null : tokens[1];
    }

    long cacheWriteTokens() {
        return tokens == null ? 0 : tokens[2];
    }

    long cacheReadTokens() {
        return tokens == null ? 0 : tokens[3];
    }
}

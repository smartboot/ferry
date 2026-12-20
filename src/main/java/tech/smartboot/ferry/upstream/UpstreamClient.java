/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.upstream;

import tech.smartboot.feat.core.client.HttpClient;
import tech.smartboot.feat.core.client.HttpPost;
import tech.smartboot.feat.core.common.FeatUtils;
import tech.smartboot.ferry.config.UpstreamConfig;
import tech.smartboot.ferry.protocol.Protocol;

import java.net.URI;
import java.nio.channels.AsynchronousChannelGroup;

/**
 * One upstream service backed by one Feat HttpClient.
 * All supported endpoints share the same Feat-managed connection pool, so
 * maxConcurrency is enforced per service rather than once per endpoint.
 * <p>
 * 鉴权头按上游协议：openai 用 {@code Authorization: Bearer}，
 * anthropic 用 {@code x-api-key} + {@code anthropic-version}。
 * <p>
 * 热更新退役语义：{@link #retire()} 之后不再有新请求使用本连接；已发出的在途请求
 * 通过 {@link #acquire()}/{@link #release()} 计数保护自己——计数归零且已退役时才真正
 * close（close 幂等）。这样换配置不会切断在途流式响应。
 */
public final class UpstreamClient {
    private final UpstreamConfig service;
    private final HttpClient client;
    private final String basePath;
    private int inflight;
    private boolean retired;
    private boolean closed;

    UpstreamClient(UpstreamConfig service, AsynchronousChannelGroup group) {
        this.service = service;
        this.client = new HttpClient(service.baseUrl());
        this.client.options().group(group);
        this.client.options().connectTimeout(Math.min(service.timeoutMs(), 5000));
        this.client.options().idleTimeout(service.timeoutMs());
        this.client.options().maxConnections(service.maxConcurrency());
        String path = URI.create(service.baseUrl()).getRawPath();
        this.basePath = path == null || "/".equals(path) ? "" : path;

    }

    /**
     * Creates a POST request for the given endpoint. Request-specific headers
     * and body are added by the execution layer.
     */
    public HttpPost client(String endpoint) {
        if (endpoint == null || !endpoint.startsWith("/")) {
            throw new IllegalArgumentException("invalid upstream endpoint: " + endpoint);
        }
        return client.post(basePath + endpoint).header(header -> {
            if (Protocol.isAnthropic(service.protocol())) {
                if (FeatUtils.isNotBlank(service.apiKey())) {
                    header.set("x-api-key", service.apiKey());
                }
                header.set("anthropic-version", Protocol.ANTHROPIC_VERSION);
            } else if (FeatUtils.isNotBlank(service.apiKey())) {
                header.set("Authorization", "Bearer " + service.apiKey());
            }
        });
    }

    public UpstreamConfig service() {
        return service;
    }

    // ------------------------------------------------------------------ 生命周期（热更新用）

    /**
     * 在途计数 +1。转发层每次用本连接发起一次候选尝试配对一次 release。
     */
    public synchronized boolean acquire() {
        if (retired || closed) {
            return false;
        }
        inflight++;
        return true;
    }

    /**
     * 在途计数 -1；归零且已退役则关闭本连接（幂等）。
     */
    public void release() {
        boolean closeNow;
        synchronized (this) {
            if (inflight <= 0) {
                throw new IllegalStateException("upstream client lease underflow");
            }
            inflight--;
            closeNow = inflight == 0 && retired && !closed;
        }
        if (closeNow) {
            close();
        }
    }

    /**
     * 退役：不再接新请求。没有在途时立即关闭。
     */
    void retire() {
        boolean closeNow;
        synchronized (this) {
            retired = true;
            closeNow = inflight == 0 && !closed;
        }
        if (closeNow) {
            close();
        }
    }

    /**
     * 关闭 Feat 客户端及其连接池（幂等）。
     */
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
        }
        client.close();
    }
}    /**
     * Creates a POST request for the given endpoint. Request-specific headers
     * and body are added by the execution layer.
     */
    public HttpPost client(String endpoint) {
        HttpClient client = clients.get(endpoint);
        if (client == null) {
            throw new IllegalArgumentException("unknown provider endpoint: " + endpoint);
        }
        return client.post().header(header -> {
            if (Protocol.isAnthropic(service.protocol())) {
                if (FeatUtils.isNotBlank(service.apiKey())) {
                    header.set("x-api-key", service.apiKey());
                }
                header.set("anthropic-version", Protocol.ANTHROPIC_VERSION);
            } else if (FeatUtils.isNotBlank(service.apiKey())) {
                header.set("Authorization", "Bearer " + service.apiKey());
            }
        });
    }

    public UpstreamConfig service() {
        return service;
    }

    // ------------------------------------------------------------------ 生命周期（热更新用）

    /**
     * 在途计数 +1。转发层每次用本连接发起一次候选尝试配对一次 release。
     */
    public void acquire() {
        inflight.incrementAndGet();
    }

    /**
     * 在途计数 -1；归零且已退役则关闭本连接（幂等）。
     */
    public void release() {
        if (inflight.decrementAndGet() == 0 && retired.get()) {
            close();
        }
    }

    /**
     * 退役：不再接新请求。没有在途时立即关闭。
     */
    void retire() {
        retired.set(true);
        if (inflight.get() == 0) {
            close();
        }
    }

    /**
     * 关闭全部端点客户端（幂等）。
     */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (HttpClient client : clients.values()) {
            client.close();
        }
    }
}

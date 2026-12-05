/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.provider;

import tech.smartboot.feat.core.client.HttpClient;
import tech.smartboot.feat.core.client.HttpPost;
import tech.smartboot.feat.core.common.FeatUtils;
import tech.smartboot.ferry.core.config.ServiceConfig;
import tech.smartboot.ferry.protocol.Protocol;

import java.nio.channels.AsynchronousChannelGroup;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A provider's immutable configuration paired with its pooled HTTP clients.
 * OpenAI 兼容服务每个端点一个 client（连接池按 URL 复用）；
 * Anthropic 服务只有 /v1/messages 一个端点。全部在构造期创建——运行期不会
 * 出现"第一个请求才建连接"的懒初始化竞态。
 * <p>
 * 鉴权头按上游协议：openai 用 {@code Authorization: Bearer}，
 * anthropic 用 {@code x-api-key} + {@code anthropic-version}。
 * <p>
 * 热更新退役语义：{@link #retire()} 之后不再有新请求使用本连接；已发出的在途请求
 * 通过 {@link #acquire()}/{@link #release()} 计数保护自己——计数归零且已退役时才真正
 * close（close 幂等）。这样换配置不会切断在途流式响应。
 */
public final class ProviderConnection {
    private final ServiceConfig service;
    private final Map<String, HttpClient> clients;
    private final AtomicInteger inflight = new AtomicInteger();
    private final AtomicBoolean retired = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    ProviderConnection(ServiceConfig service, AsynchronousChannelGroup group) {
        this.service = service;
        Map<String, HttpClient> created = new LinkedHashMap<String, HttpClient>();
        if (Protocol.isAnthropic(service.protocol())) {
            created.put(Protocol.EP_MESSAGES, newClient(service, Protocol.EP_MESSAGES, group));
        } else {
            created.put(Protocol.EP_CHAT_COMPLETIONS, newClient(service, Protocol.EP_CHAT_COMPLETIONS, group));
            created.put(Protocol.EP_COMPLETIONS, newClient(service, Protocol.EP_COMPLETIONS, group));
            created.put(Protocol.EP_EMBEDDINGS, newClient(service, Protocol.EP_EMBEDDINGS, group));
        }
        this.clients = Collections.unmodifiableMap(created);
    }

    private static HttpClient newClient(ServiceConfig service, String endpoint, AsynchronousChannelGroup group) {
        HttpClient client = new HttpClient(service.baseUrl() + endpoint);
        client.options().group(group);
        client.options().connectTimeout(Math.min(service.timeoutMs(), 5000));
        client.options().idleTimeout(service.timeoutMs());
        client.options().maxConnections(service.maxConcurrency());
        return client;
    }

    /**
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

    public ServiceConfig service() {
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

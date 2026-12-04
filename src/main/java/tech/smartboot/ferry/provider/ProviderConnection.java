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

import java.io.IOException;
import java.nio.channels.AsynchronousChannelGroup;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A provider's immutable configuration paired with its pooled HTTP client.
 * The client is dedicated to the OpenAI-compatible chat-completions endpoint.
 */
public final class ProviderConnection {
    private static final AsynchronousChannelGroup GROUP = createGroup();

    private final ServiceConfig service;
    private final HttpClient client;

    ProviderConnection(ServiceConfig service) {
        this.service = service;
        String endpoint = service.baseUrl() + "/chat/completions";
        HttpClient created = new HttpClient(endpoint);
        created.options().group(GROUP);
        created.options().connectTimeout(Math.min(service.timeoutMs(), 5000));
        created.options().idleTimeout(service.timeoutMs());
        created.options().maxConnections(service.maxConcurrency());
        this.client = created;
    }

    private static AsynchronousChannelGroup createGroup() {
        int threads = Math.max(4, Runtime.getRuntime().availableProcessors() * 2);
        ExecutorService executor = Executors.newFixedThreadPool(threads, new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger();

            @Override
            public Thread newThread(Runnable r) {
                Thread thread = new Thread(r, "ferry-upstream-io-" + seq.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }
        });
        try {
            return AsynchronousChannelGroup.withThreadPool(executor);
        } catch (IOException e) {
            throw new IllegalStateException("创建上游共享 I/O 线程组失败", e);
        }
    }

    /**
     * Creates a POST request for the configured chat-completions endpoint.
     * Request-specific headers and body are added by the execution layer.
     */
    public HttpPost client() {
        return client.post().header(header -> {
            if (FeatUtils.isNotBlank(service.apiKey())) {
                header.set("Authorization", "Bearer " + service.apiKey());
            }
        });
    }

    public ServiceConfig service() {
        return service;
    }

    public void close() {
        client.close();
    }
}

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
 * All supported endpoints share one Feat-managed connection pool and one
 * service-level concurrency limit.
 *
 * The asynchronous channel group is supplied by Ferry and is never owned here.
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
     * Creates a Feat asynchronous POST request for an upstream endpoint.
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

    /**
     * Acquire a lease only while this configuration generation is active.
     */
    public synchronized boolean acquire() {
        if (retired || closed) {
            return false;
        }
        inflight++;
        return true;
    }

    /**
     * Release one request lease. A retired client closes after its last request.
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
     * Stop accepting leases from new requests; existing requests may finish.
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
     * Close this Feat HttpClient. The shared channel group remains Ferry-owned.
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
}

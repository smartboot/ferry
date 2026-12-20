/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.upstream;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.cloud.annotation.PreDestroy;
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.config.UpstreamConfig;

import java.nio.channels.AsynchronousChannelGroup;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns the mapping and lifecycle of Feat HttpClient instances only.
 * Ferry supplies and owns the shared asynchronous channel group.
 *
 * Configuration loading and reload orchestration belong to ConfigCenter.
 * This manager eagerly builds a new client generation, atomically publishes
 * it, then retires the previous generation. In-flight requests may finish
 * on retired clients; the last lease closes that generation's Feat clients.
 */
@Bean(value = "upstreamClientManager", order = 200)
public final class UpstreamClientManager {
    @Autowired
    private volatile FerryConfig config;

    /** Shared asynchronous channel group supplied and lifecycle-managed by Ferry. */
    @Autowired
    private AsynchronousChannelGroup channelGroup;

    private volatile Map<String, UpstreamClient> clients = Collections.emptyMap();
    private final AtomicBoolean closed = new AtomicBoolean();

    @PostConstruct
    public void init() {
        clients = Collections.unmodifiableMap(build(config));
    }

    public void setConfig(FerryConfig config) {
        this.config = config;
    }

    /**
     * Publish a fully constructed generation before retiring the previous one.
     * Client lookups remain lock-free through the volatile immutable snapshot.
     */
    public synchronized void reload(FerryConfig newConfig) {
        if (closed.get()) {
            throw new IllegalStateException("upstream client manager is closed");
        }
        Map<String, UpstreamClient> fresh = build(newConfig);
        Map<String, UpstreamClient> previous = clients;
        clients = Collections.unmodifiableMap(fresh);
        config = newConfig;
        for (UpstreamClient client : previous.values()) {
            client.retire();
        }
    }

    public boolean isReady() {
        FerryConfig snapshot = config;
        return !closed.get() && snapshot != null && clients.size() == snapshot.services().size();
    }

    public UpstreamClient client(String serviceName) {
        if (closed.get()) {
            return null;
        }
        return clients.get(serviceName);
    }

    @PreDestroy
    public void destroy() {
        close();
    }

    /**
     * Close only Feat clients owned by this manager.
     * Never shut down the injected channel group; Ferry owns it.
     */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Map<String, UpstreamClient> snapshot = clients;
        clients = Collections.emptyMap();
        for (UpstreamClient client : snapshot.values()) {
            try {
                client.retire();
            } catch (Throwable ignored) {
                // Continue retiring the remaining clients.
            }
        }
    }

    private Map<String, UpstreamClient> build(FerryConfig source) {
        if (channelGroup == null) {
            throw new IllegalStateException("Ferry asynchronous channel group was not injected");
        }
        Map<String, UpstreamClient> built = new LinkedHashMap<String, UpstreamClient>();
        try {
            for (UpstreamConfig service : source.services().values()) {
                built.put(service.name(), new UpstreamClient(service, channelGroup));
            }
            return built;
        } catch (Throwable error) {
            for (UpstreamClient client : built.values()) {
                try {
                    client.close();
                } catch (Throwable ignored) {
                    // Preserve the original construction failure.
                }
            }
            throw error;
        }
    }
}

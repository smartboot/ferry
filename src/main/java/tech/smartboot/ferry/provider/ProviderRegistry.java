/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.provider;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.cloud.annotation.PreDestroy;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.core.config.ServiceConfig;

import java.io.IOException;
import java.nio.channels.AsynchronousChannelGroup;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns the provider connection pool for the lifetime of the application.
 * Connections are created eagerly from the validated startup configuration so
 * an invalid or missing provider cannot first appear as a request-time surprise.
 * <p>
 * Bean order is higher than {@code Forwarder} so that on shutdown the execution
 * layer can cancel in-flight requests before this registry closes HttpClients.
 */
@Bean(value = "providerRegistry", order = 100)
public final class ProviderRegistry {
    @Autowired
    private FerryConfig config;

    private volatile Map<String, ProviderConnection> connections = Collections.emptyMap();
    private ExecutorService ioExecutor;
    private AsynchronousChannelGroup channelGroup;
    private final AtomicBoolean closed = new AtomicBoolean();

    @PostConstruct
    public void init() {
        Map<String, ProviderConnection> initialized = new LinkedHashMap<String, ProviderConnection>();
        try {
            int threads = Math.max(4, Runtime.getRuntime().availableProcessors() * 2);
            ioExecutor = Executors.newFixedThreadPool(threads, new ThreadFactory() {
                private final AtomicInteger sequence = new AtomicInteger();

                @Override
                public Thread newThread(Runnable task) {
                    Thread thread = new Thread(task, "ferry-upstream-io-" + sequence.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }
            });
            channelGroup = AsynchronousChannelGroup.withThreadPool(ioExecutor);
            for (ServiceConfig service : config.services().values()) {
                initialized.put(service.name(), new ProviderConnection(service, channelGroup));
            }
        } catch (Throwable e) {
            for (ProviderConnection connection : initialized.values()) {
                try {
                    connection.close();
                } catch (Throwable ignored) {
                    // Preserve the initialization failure.
                }
            }
            shutdownRuntime();
            throw new IllegalStateException("初始化 Provider 连接池失败", e);
        }
        connections = Collections.unmodifiableMap(initialized);
    }

    public void setConfig(FerryConfig config) {
        this.config = config;
    }

    /**
     * Returns true when the registry is open and every configured provider has a client.
     */
    public boolean isReady() {
        return !closed.get() && connections.size() == config.services().size();
    }

    /**
     * Returns the startup-created connection, or null when the provider is unknown
     * or the registry has already closed.
     */
    public ProviderConnection connection(String provider) {
        if (closed.get()) {
            return null;
        }
        return connections.get(provider);
    }

    /**
     * Closes all provider clients before shutting down the shared channel group
     * and its executor, both of which are owned by this registry.
     */
    @PreDestroy
    public void destroy() {
        close();
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Map<String, ProviderConnection> snapshot = connections;
        connections = Collections.emptyMap();
        for (ProviderConnection connection : snapshot.values()) {
            try {
                connection.close();
            } catch (Throwable ignored) {
                // Continue closing the remaining provider clients.
            }
        }
        shutdownRuntime();
    }

    private void shutdownRuntime() {
        if (channelGroup != null) {
            try {
                channelGroup.shutdownNow();
            } catch (IOException ignored) {
                // The executor is also shut down below.
            }
            channelGroup = null;
        }
        if (ioExecutor != null) {
            ioExecutor.shutdownNow();
            ioExecutor = null;
        }
    }
}

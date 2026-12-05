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
 * <p>
 * 热更新：{@link #reload(FerryConfig)} 构建新一代连接并原子替换；
 * 旧代立即退役（不再接新请求），但已发出的在途请求持有旧代连接直到收尾——
 * 退役连接的最后一个在途请求释放时才真正关闭。失败的新配置不碰运行时。
 */
@Bean(value = "providerRegistry", order = 100)
public final class ProviderRegistry {
    /**
     * 当前生效配置。volatile：reload 在锁内换值，但请求线程（管理面视图、鉴权）
     * 是无锁读——没有可见性保证的话，读线程可能一直看到旧快照。
     * {@code @Autowired}：容器装配阶段注入初始快照（Bean 名 "config"，order=0
     * 先于本 Bean 完成装载）；缺了注解 feat-cloud 不会生成 setConfig 注入，
     * 启动时这里的值是 null。
     */
    @Autowired
    private volatile FerryConfig config;

    private volatile Map<String, ProviderConnection> connections = Collections.emptyMap();
    private ExecutorService ioExecutor;
    private AsynchronousChannelGroup channelGroup;
    private final AtomicBoolean closed = new AtomicBoolean();

    @PostConstruct
    public void init() {
        Map<String, ProviderConnection> initialized = new LinkedHashMap<String, ProviderConnection>();
        try {
            createRuntime();
            initialized.putAll(build(config));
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
     * 当前生效的配置快照（reload 换代后立即是新值）。管理面视图与鉴权从这里读，
     * 不各自持有可变引用。
     */
    public FerryConfig config() {
        FerryConfig current = config;
        if (current == null) {
            throw new IllegalStateException("配置尚未装载");
        }
        return current;
    }

    /**
     * 热更新：新一代连接构建成功后原子替换；旧代退役、在途请求收尾后自然关闭。
     * 新配置的校验在调用方（ConfigLoader）完成——校验失败根本到不了这里。
     * synchronized：reload 期间 connection() 仍读 volatile 快照，不受阻塞影响。
     */
    public synchronized void reload(FerryConfig newConfig) {
        if (closed.get()) {
            throw new IllegalStateException("registry 已关闭");
        }
        createRuntime();
        Map<String, ProviderConnection> fresh = build(newConfig);
        Map<String, ProviderConnection> old = connections;
        connections = Collections.unmodifiableMap(fresh);
        this.config = newConfig;
        for (ProviderConnection connection : old.values()) {
            connection.retire();
        }
    }

    /**
     * Returns true when the registry is open and every configured provider has a client.
     */
    public boolean isReady() {
        return !closed.get() && connections.size() == config.services().size();
    }

    /**
     * Returns the current connection, or null when the provider is unknown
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
                connection.retire();
            } catch (Throwable ignored) {
                // Continue closing the remaining provider clients.
            }
        }
        shutdownRuntime();
    }

    // ------------------------------------------------------------------ 内部

    private void createRuntime() {
        if (ioExecutor != null) {
            return;
        }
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
        try {
            channelGroup = AsynchronousChannelGroup.withThreadPool(ioExecutor);
        } catch (IOException e) {
            ioExecutor.shutdownNow();
            ioExecutor = null;
            throw new IllegalStateException("创建上游 IO 线程组失败", e);
        }
    }

    private Map<String, ProviderConnection> build(FerryConfig source) {
        Map<String, ProviderConnection> built = new LinkedHashMap<String, ProviderConnection>();
        for (ServiceConfig service : source.services().values()) {
            built.put(service.name(), new ProviderConnection(service, channelGroup));
        }
        return built;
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

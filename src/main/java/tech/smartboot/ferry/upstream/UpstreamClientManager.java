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
 * Owns the upstream HTTP client pool for the lifetime of the application.
 * Connections are created eagerly from the validated startup configuration so
 * an invalid or missing provider cannot first appear as a request-time surprise.
 * <p>
 * Bean order (200) is above the DataPlaneController unit (127). On shutdown the
 * controller's @PreDestroy runs first, cancelling in-flight requests before this
 * manager closes the shared upstream IO pool.
 * Hot-swap draining is unaffected (UpstreamClient acquire/release/retire
 * runs independently of Bean shutdown).
 * <p>
 * 配置的装载与换代编排不在本类（那是 {@code ConfigCenter} 的职责）：本类只消费
 * 传入的配置快照构建连接池——初始代在 {@code @PostConstruct} 读 {@code config} Bean
 * （order=0，ConfigCenter order=1 装填），运行期换代由 ConfigCenter.reloadFromDb 调
 * {@link #reload(FerryConfig)} 驱动。
 * <p>
 * 热更新：{@link #reload(FerryConfig)} 构建新一代连接并原子替换；
 * 旧代立即退役（不再接新请求），但已发出的在途请求持有旧代连接直到收尾——
 * 退役连接的最后一个在途请求释放时才真正关闭。失败的新配置不碰运行时。
 */
@Bean(value = "upstreamClientManager", order = 200)
public final class UpstreamClientManager {
    /**
     * 启动代配置（{@code config} Bean，order=0；ConfigBootstrap 时代的口径延续）。
     * volatile：reload 在锁内换值，isReady 等无锁读需要可见性保证。
     * {@code @Autowired}：容器装配阶段注入初始快照；缺了注解 feat-cloud 不会生成
     * setConfig 注入，启动时这里的值是 null。
     */
    @Autowired
    private volatile FerryConfig config;

    private volatile Map<String, UpstreamClient> connections = Collections.emptyMap();
    private ExecutorService ioExecutor;
    private AsynchronousChannelGroup channelGroup;
    private final AtomicBoolean closed = new AtomicBoolean();

    @PostConstruct
    public void init() {
        Map<String, UpstreamClient> initialized = new LinkedHashMap<String, UpstreamClient>();
        try {
                initialized.putAll(build(config));
        } catch (Throwable e) {
            for (UpstreamClient connection : initialized.values()) {
                try {
                    connection.close();
                } catch (Throwable ignored) {
                    // Preserve the initialization failure.
                }
            }
            shutdownRuntime();
            throw new IllegalStateException("初始化上游 HTTP 客户端失败", e);
        }
        connections = Collections.unmodifiableMap(initialized);
    }

    public void setConfig(FerryConfig config) {
        this.config = config;
    }

    /**
     * 热更新：新一代连接构建成功后原子替换；旧代退役、在途请求收尾后自然关闭。
     * 新配置的校验在调用方（ConfigLoader）完成——校验失败根本到不了这里。
     * synchronized：reload 期间 client() 仍读 volatile 快照，不受阻塞影响。
     */
    public synchronized void reload(FerryConfig newConfig) {
        if (closed.get()) {
            throw new IllegalStateException("upstream client manager 已关闭");
        }
        createRuntime();
        Map<String, UpstreamClient> fresh = build(newConfig);
        Map<String, UpstreamClient> old = connections;
        connections = Collections.unmodifiableMap(fresh);
        this.config = newConfig;
        for (UpstreamClient connection : old.values()) {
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
     * or the manager has already closed.
     */
    public UpstreamClient client(String provider) {
        if (closed.get()) {
            return null;
        }
        return connections.get(provider);
    }

    /**
     * Closes all upstream clients before shutting down the shared channel group
     * and its executor, both of which are owned by this manager.
     */
    @PreDestroy
    public void destroy() {
        close();
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Map<String, UpstreamClient> snapshot = connections;
        connections = Collections.emptyMap();
        for (UpstreamClient connection : snapshot.values()) {
            try {
                connection.retire();
            } catch (Throwable ignored) {
                // Continue closing the remaining upstream clients.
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

    private Map<String, UpstreamClient> build(FerryConfig source) {
        Map<String, UpstreamClient> built = new LinkedHashMap<String, UpstreamClient>();
        for (UpstreamConfig service : source.services().values()) {
            built.put(service.name(), new UpstreamClient(service, channelGroup));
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

    private Map<String, UpstreamClient> build(FerryConfig source) {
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

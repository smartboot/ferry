/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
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
 * 一个 provider 的"配置 + 连接"配对：按 {@link ServiceConfig} 的声明建出池化的
 * {@link HttpClient}（连接跨请求复用，{@code max-concurrency} 即该 provider 的连接数上限，
 * 见 ADR-0008）。构造时注入共享线程组、超时与连接上限。
 * <p>
 * 职责边界：{@code ServiceConfig} 只描述"怎么连"（不可变快照），本类持有"真的在连"
 * （活资源）——M2 热加载换配置时，替换的是新一代 {@code ProviderConnection}，
 * 旧实例等在途请求收尾再退役，退役编排归 {@link ProviderRegistry}。
 */
public final class ProviderConnection {
    /**
     * 全部 provider 共享的上游 I/O 线程组。共享不是调优而是保命：{@code HttpClient}
     * 默认自建 {@link AsynchronousChannelGroup}，等于每个客户端带一组线程，服务一多
     * 就 "unable to create new native thread"。
     */
    private static final AsynchronousChannelGroup GROUP = createGroup();

    private final ServiceConfig service;
    private final HttpClient client;

    ProviderConnection(ServiceConfig service) {
        this.service = service;
        HttpClient created = new HttpClient(service.baseUrl());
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
     * 消息转发用的池化客户端。返回实例跨请求共享，调用方只发起请求、不碰生命周期。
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
}

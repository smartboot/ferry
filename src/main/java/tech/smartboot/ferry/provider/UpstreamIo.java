/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.provider;

import tech.smartboot.feat.core.client.HttpOptions;
import tech.smartboot.ferry.core.config.ServiceConfig;

import java.io.IOException;
import java.nio.channels.AsynchronousChannelGroup;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 上游 I/O 线程组的唯一来源。
 * <p>
 * 数据面按 service 持有池化的 {@code HttpClient}（{@code ChatProxy#createRequest}），
 * 每个客户端配置一次 {@code HttpOptions}：线程组换成共享的，超时与连接上限按
 * service 的声明注入。
 * <p>
 * 共享线程组不是调优而是保命：{@code HttpClient} 默认自建 {@link AsynchronousChannelGroup}，
 * 等于每个客户端带一组线程，服务一多就 "unable to create new native thread"。
 */
public final class UpstreamIo {
    private static final AsynchronousChannelGroup GROUP = createGroup();

    private UpstreamIo() {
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
     * 把服务的连接参数翻译成 HttpOptions：共享线程组 + 超时 + 单客户端连接上限。
     */
    public static Consumer<HttpOptions> tuning(final ServiceConfig service) {
        return new Consumer<HttpOptions>() {
            @Override
            public void accept(HttpOptions options) {
                options.group(GROUP);
                options.connectTimeout(Math.min(service.timeoutMs(), 5000));
                options.idleTimeout(service.timeoutMs());
                options.maxConnections(service.maxConcurrency());
            }
        };
    }
}

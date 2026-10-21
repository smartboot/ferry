/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.provider;

import tech.smartboot.feat.core.client.HttpOptions;
import tech.smartboot.ferry.core.config.ProviderConfig;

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
 * feat-ai 的 {@code Provider.createRequest} 内部用 {@code Feat.postJson(...)} 新建 HttpClient，
 * 客户端实例归它管，我们插不进去；但 {@code ChatOptions#httpOptions(Consumer)} 会在那之前被回调，
 * 于是可以把线程组换成共享的。
 * <p>
 * 这一步不是调优而是保命：HttpClient 默认自建 {@link AsynchronousChannelGroup}，
 * 等于每个请求带一组线程，几百并发就 "unable to create new native thread"。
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
     * 把 provider 的连接参数翻译成 HttpOptions：共享线程组 + 超时 + 单客户端连接上限。
     */
    public static Consumer<HttpOptions> tuning(final ProviderConfig provider) {
        return new Consumer<HttpOptions>() {
            @Override
            public void accept(HttpOptions options) {
                options.group(GROUP);
                options.connectTimeout(Math.min(provider.timeoutMs(), 5000));
                options.idleTimeout(provider.timeoutMs());
                options.maxConnections(provider.maxConcurrency());
            }
        };
    }
}

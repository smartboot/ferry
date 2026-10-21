/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.provider;

import tech.smartboot.feat.Feat;
import tech.smartboot.feat.core.client.HttpClient;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.ferry.core.config.ProviderConfig;

import java.io.IOException;
import java.nio.channels.AsynchronousChannelGroup;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 上游连接池。
 * <p>
 * 两个不能省的点：
 * <ul>
 *   <li>TLS 握手 + TCP 建连的成本远高于一次普通请求，HttpClient 必须按 provider 复用，绝不能每请求 new；</li>
 *   <li>所有上游共享一个 {@link AsynchronousChannelGroup}。feat 的 HttpClient 默认自建线程组，
 *       等于每条上游连接带一组线程，1000 并发直接 "unable to create new native thread"。
 *       共享之后连接数可以远大于线程数——这才是 AIO 该有的样子。</li>
 * </ul>
 */
public final class UpstreamPool {
    private static final Logger LOGGER = LoggerFactory.getLogger(UpstreamPool.class);

    private static final AsynchronousChannelGroup SHARED_GROUP = createSharedGroup();

    private final Map<String, Entry> entries = new ConcurrentHashMap<String, Entry>();

    private static AsynchronousChannelGroup createSharedGroup() {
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

    public Lease acquire(ProviderConfig provider) {
        Entry entry = entries.get(provider.fingerprint());
        if (entry == null) {
            Entry created = new Entry(createClient(provider));
            Entry existing = entries.putIfAbsent(provider.fingerprint(), created);
            entry = existing != null ? existing : created;
        }
        entry.refs.incrementAndGet();
        return new Lease(entry);
    }

    public void closeAll() {
        for (Entry entry : entries.values()) {
            entry.retired = true;
            entry.closeIfIdle();
        }
        entries.clear();
    }

    public int size() {
        return entries.size();
    }

    private static HttpClient createClient(ProviderConfig provider) {
        return Feat.httpClient(provider.baseUrl(), options -> {
            options.group(SHARED_GROUP);
            options.maxConnections(provider.maxConcurrency());
            options.connectTimeout(Math.min(provider.timeoutMs(), 5000));
            options.idleTimeout(provider.timeoutMs());
        });
    }

    /**
     * 连接租约。引用计数的意义：关闭连接池时，在途请求必须能把它用完再关，
     * 否则正在输出的回答会被拦腰切断。
     */
    public static final class Lease {
        private final Entry entry;
        private boolean released;

        private Lease(Entry entry) {
            this.entry = entry;
        }

        public HttpClient client() {
            return entry.client;
        }

        public void release() {
            if (released) {
                return;
            }
            released = true;
            entry.refs.decrementAndGet();
            entry.closeIfIdle();
        }
    }

    private static final class Entry {
        private final HttpClient client;
        private final AtomicInteger refs = new AtomicInteger();
        private volatile boolean retired;

        private Entry(HttpClient client) {
            this.client = client;
        }

        private void closeIfIdle() {
            if (retired && refs.get() <= 0) {
                try {
                    client.close();
                } catch (Throwable t) {
                    LOGGER.warn("关闭上游连接池失败: {}", t.getMessage());
                }
            }
        }
    }
}

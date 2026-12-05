/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一个模型 API 入口的基础限流（M2：简单限流/配额）：
 * <ul>
 *   <li><b>rate-limit</b>（QPS）：连续补水的令牌桶，桶容量 = 1 秒的量——允许秒级小突发，
 *       不允许攒出长突发。拒绝时建议 {@code Retry-After} 等于补满 1 个 token 的时间。</li>
 *   <li><b>max-concurrency</b>（在途上限）：入口级在途请求数，保护后端与网关自身内存。
 *       拿到 {@link Lease} 的请求在终态时必须 release（挂 {@code RequestInfo} 随转发层收口）。</li>
 * </ul>
 * 两个维度都省略（0）= 不限。全部单进程内存态，重启归零。
 */
final class RequestLimiter {
    private final int rateLimit;
    private final int maxConcurrency;
    private final AtomicInteger inFlight = new AtomicInteger();
    /** 令牌桶（synchronized 保护：补水和扣减必须原子，否则限不住）。 */
    private double tokens;
    private long lastRefillNanos;

    RequestLimiter(int rateLimit, int maxConcurrency) {
        this.rateLimit = rateLimit;
        this.maxConcurrency = maxConcurrency;
        this.tokens = Math.max(1, rateLimit);
        this.lastRefillNanos = System.nanoTime();
    }

    /**
     * 尝试准入。返回 null 表示拒绝（携带原因与建议等待毫秒数）。
     */
    Acquisition tryAcquire() {
        if (maxConcurrency > 0 && inFlight.get() >= maxConcurrency) {
            return Acquisition.rejected(RejectReason.CONCURRENCY, 1000);
        }
        if (rateLimit > 0 && !tryConsumeToken()) {
            return Acquisition.rejected(RejectReason.RATE, retryAfterMillis());
        }
        inFlight.incrementAndGet();
        return Acquisition.granted(new Lease());
    }

    private synchronized boolean tryConsumeToken() {
        long now = System.nanoTime();
        tokens = Math.min(Math.max(1, rateLimit), tokens + (now - lastRefillNanos) / 1_000_000_000.0 * rateLimit);
        lastRefillNanos = now;
        if (tokens >= 1) {
            tokens -= 1;
            return true;
        }
        return false;
    }

    /**
     * 补满 1 个 token 所需毫秒（向上取整，至少 1ms）。
     */
    private synchronized long retryAfterMillis() {
        double deficit = Math.max(0, 1 - tokens);
        return Math.max(1, (long) Math.ceil(deficit / rateLimit * 1000));
    }

    /** 准入结果。 */
    static final class Acquisition {
        final boolean granted;
        final Lease lease;
        final RejectReason reason;
        final long retryAfterMillis;

        private Acquisition(boolean granted, Lease lease, RejectReason reason, long retryAfterMillis) {
            this.granted = granted;
            this.lease = lease;
            this.reason = reason;
            this.retryAfterMillis = retryAfterMillis;
        }

        static Acquisition granted(Lease lease) {
            return new Acquisition(true, lease, null, 0);
        }

        static Acquisition rejected(RejectReason reason, long retryAfterMillis) {
            return new Acquisition(false, null, reason, retryAfterMillis);
        }
    }

    enum RejectReason {
        RATE, CONCURRENCY
    }

    /** 在途租约：终态时 release（幂等）。 */
    final class Lease {
        private final AtomicInteger released = new AtomicInteger();

        void release() {
            if (released.compareAndSet(false, true)) {
                inFlight.decrementAndGet();
            }
        }
    }
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.route;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 首字节延迟的 EWMA。
 * <p>
 * latency-first 策略的输入。为什么是 EWMA 而不是滑动窗口：网关只关心"现在哪个上游快"，
 * 滑动窗口要维护样本队列，EWMA 一个 long 就够，且天然按指数遗忘旧数据。
 * <p>
 * α 取 0.2：约等于最近 5 次请求的加权平均。窗口太短会被抖动带偏，太长对新模型不公平
 * （见 docs/05 §5.2）。
 */
public final class LatencyStats {
    private static final double ALPHA = 0.2D;

    private final Map<String, Long> ewmaNanos = new ConcurrentHashMap<String, Long>();

    /**
     * 记录一次成功请求的首字延迟。未知的候选返回 -1，排序时会被排在前面——
     * 没有数据就该去试一次，否则新加的上游永远拿不到流量。
     */
    public void observe(String key, long firstByteNanos) {
        if (firstByteNanos <= 0) {
            return;
        }
        Long old = ewmaNanos.get(key);
        if (old == null) {
            ewmaNanos.put(key, firstByteNanos);
            return;
        }
        ewmaNanos.put(key, (long) (ALPHA * firstByteNanos + (1 - ALPHA) * old));
    }

    public long nanos(String key) {
        Long v = ewmaNanos.get(key);
        return v == null ? -1L : v;
    }

    public int size() {
        return ewmaNanos.size();
    }
}

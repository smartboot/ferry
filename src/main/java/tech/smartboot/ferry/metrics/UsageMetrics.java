/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.metrics;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.ferry.config.UpstreamConfig;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * 进程内用量与延迟粗统计（M2：Token 粗统计与基础用量可见）。
 * <p>
 * 维度与口径：
 * <ul>
 *   <li><b>路由维度</b> {@code api × model × service}——回答"哪个入口的哪个模型走了哪个上游、
 *       成功率多少、延迟多少、token 消耗多少"。<b>每个请求只在终态 service 行计数一次</b>；
 *       一个候选都没连上的请求归到保留行 {@code service="-"}（ConfigLoader 禁止服务起名 "-"，
 *       避免歧义）。</li>
 *   <li><b>消费者维度</b> {@code api × keyHash}——key 只留 sha256 前 8 位，
 *       审计能看到"是哪把 key"，但拿不回原文。</li>
 *   <li>{@code inFlight} 是进程级 gauge，不分维度——它回答的是"现在有多少请求在路上"。</li>
 * </ul>
 * 计数口径：
 * <ul>
 *   <li>{@code requests}：终态请求数（进入转发层且已有终态）；</li>
 *   <li>{@code retries}：候选切换次数（可重试状态码或网络错误导致的换上游）；</li>
 *   <li>{@code upstreamFailures}：按"出错的候选"归到该 service 名下——统计哪个上游不稳；
 *       终态 4xx 透传不算失败，只是终态；</li>
 *   <li>{@code success}：终态 2xx；{@code failed}：终态非 2xx（含降级耗尽后的网关 502/503）；</li>
 *   <li>token 只在上游响应带 usage 时可得（JSON 的 usage 字段 / SSE 的 usage 帧），
 *       {@code withUsage} 反映覆盖率——不高不丢人，但要看得见。</li>
 * </ul>
 * 单进程内存计数，重启归零；不承诺精确计费，只承诺趋势可见。所有字段都是
 * {@link AtomicLong}，读时快照——各字段之间可能有瞬间不一致，粗统计可接受。
 */
@Bean(value = "usageMetrics")
public final class UsageMetrics {

    /** 单价快照（成本估算旁路）。测试直 new 时可空——估算跳过 */
    @Autowired
    private ModelPrices modelPrices;
    /** 网关级行的 service 名（"一个候选都没连上"的归处）。ConfigLoader 禁止服务用它命名。 */
    public static final String GATEWAY_ROW = UpstreamConfig.RESERVED_NAME;
    /** 不可见分隔符：api/model/service 名都不含它，拼接 key 不会歧义。 */
    private static final String SEP = "\u0001";

    private final long startedAtMillis = System.currentTimeMillis();
    private final AtomicLong inFlight = new AtomicLong();
    /** api × model × service -> 统计。key 用不可见分隔符拼接，维度值来自配置与请求体。 */
    private final ConcurrentHashMap<String, UsageStat> byRoute = new ConcurrentHashMap<String, UsageStat>();
    /** api × keyHash -> 统计。 */
    private final ConcurrentHashMap<String, KeyStat> byKey = new ConcurrentHashMap<String, KeyStat>();
    /** 最近请求明细（ring buffer，重启即失——"最近发生了什么"的旁路视图，不承诺持久化）。 */
    private final RequestLog requestLog = new RequestLog(200);
    /** service × 上游模型 -> 成本估算统计（token 消耗与估算金额，按币种分组汇总在视图层）。 */
    private final ConcurrentHashMap<String, UpstreamStat> byUpstream = new ConcurrentHashMap<String, UpstreamStat>();
    /** 按分钟的滑动窗口（60 槽 = 1 小时，进程级）——回答"最近几分钟怎么样"。 */
    private final MinuteBuckets minuteBuckets = new MinuteBuckets(60);

    // ------------------------------------------------------------------ 记录

    /**
     * 请求进入转发层：inFlight +1，消费者维度计一次请求。终态由 {@link #requestCompleted} 对称收口。
     */
    public void requestStarted(String api, String model, String keyHash) {
        inFlight.incrementAndGet();
        keyStat(api, keyHash).requests.incrementAndGet();
    }

    /**
     * 一个候选尝试失败（网络错误，或可重试状态码触发切换）：按出错候选的 service 归因。
     */
    public void upstreamAttemptFailed(String api, String model, String failedService) {
        routeStat(api, model, failedService).upstreamFailures.incrementAndGet();
    }

    /**
     * 候选切换：换下一个上游继续。
     */
    public void retrySwitch(String api, String model, String fromService) {
        routeStat(api, model, fromService).retries.incrementAndGet();
    }

    /**
     * 终态。status 是客户端最终收到的状态码（上游成功回包时是上游状态码，降级耗尽是网关自己的 502/503）。
     * finalService 为 null 表示一个候选都没连上（归到保留行 {@link #GATEWAY_ROW}）。
     * tokens 仅在解析到 usage 时非 null。
     */
    public void requestCompleted(String api, String model, String keyHash, String finalService,
                                 String upstreamModel, int status, long durationMs, Long firstByteMs,
                                 long bytesOut, Long promptTokens, Long completionTokens,
                                 long cacheWriteTokens, long cacheReadTokens) {
        inFlight.decrementAndGet();
        minuteBuckets.record(status, Math.max(0, durationMs));
        UsageStat stat = routeStat(api, model, finalService == null ? GATEWAY_ROW : finalService);
        stat.requests.incrementAndGet();
        if (status >= 200 && status < 300) {
            stat.success.incrementAndGet();
        } else {
            stat.failed.incrementAndGet();
            keyStat(api, keyHash).failed.incrementAndGet();
        }
        long duration = Math.max(0, durationMs);
        stat.durationSumMs.addAndGet(duration);
        stat.durationCount.incrementAndGet();
        stat.durationMaxMs.accumulateAndGet(duration, Math::max);
        if (firstByteMs != null) {
            long firstByte = Math.max(0, firstByteMs);
            stat.firstByteSumMs.addAndGet(firstByte);
            stat.firstByteCount.incrementAndGet();
        }
        stat.bytesOut.addAndGet(Math.max(0, bytesOut));
        if (promptTokens != null && completionTokens != null) {
            stat.withUsage.incrementAndGet();
            stat.promptTokens.addAndGet(Math.max(0, promptTokens));
            stat.completionTokens.addAndGet(Math.max(0, completionTokens));
            stat.cacheWriteTokens.addAndGet(Math.max(0, cacheWriteTokens));
            stat.cacheReadTokens.addAndGet(Math.max(0, cacheReadTokens));
        }
        // 成本估算（旁路）：请求发生时刻 × 生效区间的单价 × token 四元组。
        // 未定价 / 无 usage / 一个候选都没连上 = 不估算；估算失败绝不影响计数。
        long now = System.currentTimeMillis();
        Double cost = null;
        if (promptTokens != null && completionTokens != null
                && finalService != null && modelPrices != null) {
            try {
                cost = modelPrices.estimate(finalService, upstreamModel, now,
                        promptTokens, completionTokens, cacheWriteTokens, cacheReadTokens);
            } catch (RuntimeException ignored) {
                // 估算是旁路，任何异常都按未定价处理
            }
        }
        requestLog.record(api, model, keyHash,
                finalService == null ? GATEWAY_ROW : finalService,
                upstreamModel == null ? "" : upstreamModel,
                status, duration, promptTokens, completionTokens,
                cacheWriteTokens, cacheReadTokens, cost);
        if (cost != null) {
            upstreamStat(finalService, upstreamModel)
                    .record(promptTokens, completionTokens, cacheWriteTokens, cacheReadTokens,
                            cost, modelPrices.currencyOf(finalService, upstreamModel, now));
        }
    }

    // ------------------------------------------------------------------ 视图

    /**
     * 最近请求明细（{@code GET /admin/logs} 的响应体）。最新在前，最多 {@code limit} 条。
     */
    public JSONObject recentRequests(int limit) {
        return requestLog.toJson(limit);
    }

    /**
     * 用量数据的 JSONObject 形态（{@code GET /admin/usage} 的响应体）。
     */
    public JSONObject usageData() {
        JSONObject root = new JSONObject(new LinkedHashMap<String, Object>());
        root.put("since", startedAtMillis);
        root.put("uptimeSeconds", (System.currentTimeMillis() - startedAtMillis) / 1000);
        root.put("inFlight", inFlight.get());

        // 时间窗口（进程级）：事故时回答"最近几分钟怎么样"，不受"自启动以来"的长尾稀释
        JSONObject windows = new JSONObject(new LinkedHashMap<String, Object>());
        windows.put("last5m", minuteBuckets.toJson(5));
        windows.put("last1h", minuteBuckets.toJson(60));
        root.put("windows", windows);

        List<UsageStat> routes = new ArrayList<UsageStat>(byRoute.values());
        routes.sort(Comparator.comparing((UsageStat s) -> s.api).thenComparing(s -> s.model)
                .thenComparing(s -> s.service));
        JSONArray routeArray = new JSONArray();
        for (UsageStat stat : routes) {
            routeArray.add(stat.toJson());
        }
        root.put("routes", routeArray);

        List<KeyStat> keys = new ArrayList<KeyStat>(byKey.values());
        keys.sort(Comparator.comparing((KeyStat s) -> s.api).thenComparing(s -> s.keyHash));
        JSONArray keyArray = new JSONArray();
        for (KeyStat stat : keys) {
            keyArray.add(stat.toJson());
        }
        root.put("keys", keyArray);

        List<UpstreamStat> upstreams = new ArrayList<UpstreamStat>(byUpstream.values());
        upstreams.sort(Comparator.comparing((UpstreamStat s) -> s.service).thenComparing(s -> s.model));
        JSONArray upstreamArray = new JSONArray();
        // 按币种分组的总估算金额（估算口径：已定价且带 usage 的请求；两者任缺 = 不计入）
        Map<String, Double> costByCurrency = new LinkedHashMap<String, Double>();
        for (UpstreamStat stat : upstreams) {
            upstreamArray.add(stat.toJson());
            if (stat.currency != null) {
                Double sum = costByCurrency.get(stat.currency);
                costByCurrency.put(stat.currency, (sum == null ? 0 : sum) + stat.costSum());
            }
        }
        root.put("upstreams", upstreamArray);
        if (!costByCurrency.isEmpty()) {
            JSONArray costs = new JSONArray();
            for (Map.Entry<String, Double> entry : costByCurrency.entrySet()) {
                JSONObject cost = new JSONObject(new LinkedHashMap<String, Object>());
                cost.put("currency", entry.getKey());
                cost.put("amount", Math.round(entry.getValue() * 1e6) / 1e6d);
                costs.add(cost);
            }
            root.put("estimatedCosts", costs);
        }
        return root;
    }


    /**
     * {@code GET /admin/metrics} 的 Prometheus 文本视图。
     * 指标名与标签维度和 JSON 视图一致，可被 Prometheus 抓取。
     */
    public String prometheus() {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("# TYPE ferry_inflight gauge\n");
        sb.append("ferry_inflight ").append(inFlight.get()).append('\n');
        for (UsageStat stat : byRoute.values()) {
            String labels = "api=\"" + escape(stat.api) + "\",model=\"" + escape(stat.model)
                    + "\",service=\"" + escape(stat.service) + "\"";
            sb.append("ferry_requests_total{").append(labels).append("} ").append(stat.requests.get()).append('\n');
            sb.append("ferry_requests_success_total{").append(labels).append("} ").append(stat.success.get()).append('\n');
            sb.append("ferry_requests_failed_total{").append(labels).append("} ").append(stat.failed.get()).append('\n');
            sb.append("ferry_retries_total{").append(labels).append("} ").append(stat.retries.get()).append('\n');
            sb.append("ferry_upstream_failures_total{").append(labels).append("} ")
                    .append(stat.upstreamFailures.get()).append('\n');
            if (stat.withUsage.get() > 0) {
                sb.append("ferry_tokens_prompt_total{").append(labels).append("} ")
                        .append(stat.promptTokens.get()).append('\n');
                sb.append("ferry_tokens_completion_total{").append(labels).append("} ")
                        .append(stat.completionTokens.get()).append('\n');
            }
            if (stat.durationCount.get() > 0) {
                sb.append("ferry_duration_ms_avg{").append(labels).append("} ")
                        .append(stat.durationSumMs.get() / stat.durationCount.get()).append('\n');
                sb.append("ferry_duration_ms_max{").append(labels).append("} ")
                        .append(stat.durationMaxMs.get()).append('\n');
                sb.append("ferry_bytes_out_total{").append(labels).append("} ").append(stat.bytesOut.get()).append('\n');
            }
            if (stat.firstByteCount.get() > 0) {
                sb.append("ferry_first_byte_ms_avg{").append(labels).append("} ")
                        .append(stat.firstByteSumMs.get() / stat.firstByteCount.get()).append('\n');
            }
        }
        return sb.toString();
    }

    public void setModelPrices(ModelPrices modelPrices) {
        this.modelPrices = modelPrices;
    }

    public long startedAtMillis() {
        return startedAtMillis;
    }

    public long totalInflight() {
        return inFlight.get();
    }

    private UsageStat routeStat(String api, String model, String service) {
        String key = api + SEP + model + SEP + service;
        UsageStat stat = byRoute.get(key);
        if (stat == null) {
            stat = new UsageStat(api, model, service);
            UsageStat existing = byRoute.putIfAbsent(key, stat);
            return existing == null ? stat : existing;
        }
        return stat;
    }

    private KeyStat keyStat(String api, String keyHash) {
        String key = api + SEP + keyHash;
        KeyStat stat = byKey.get(key);
        if (stat == null) {
            stat = new KeyStat(api, keyHash);
            KeyStat existing = byKey.putIfAbsent(key, stat);
            return existing == null ? stat : existing;
        }
        return stat;
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private UpstreamStat upstreamStat(String service, String upstreamModel) {
        String key = (service == null ? GATEWAY_ROW : service) + SEP
                + (upstreamModel == null ? "" : upstreamModel);
        UpstreamStat stat = byUpstream.get(key);
        if (stat == null) {
            stat = new UpstreamStat(service == null ? GATEWAY_ROW : service,
                    upstreamModel == null ? "" : upstreamModel);
            UpstreamStat existing = byUpstream.putIfAbsent(key, stat);
            return existing == null ? stat : existing;
        }
        return stat;
    }

    /**
     * 按分钟的滑动窗口（进程级）。写线程（Forwarder 终态收口）与读线程（/admin/usage）并发：
     * 槽位是不可变分钟对象数组，同一分钟内的写先取槽（按分钟戳校验属主，过期即整体换新）
     * 再累加。并发同分钟换槽会覆盖对端的部分累计——粗统计口径下的可接受误差（与 RequestLog 同一
     * 既定口径）。分钟对象内仍是 AtomicLong，避免"取槽后跨线程增量丢失"的更常见路径。
     */
    static final class MinuteBuckets {
        private final AtomicReferenceArray<MinuteStat> slots;
        /** 递增序号：index = epochMinute % capacity，分钟戳写进槽对象判新旧。 */
        private static final long SECONDS_PER_MINUTE = 60L;

        MinuteBuckets(int capacity) {
            this.slots = new AtomicReferenceArray<MinuteStat>(capacity);
        }

        void record(int status, long durationMs) {
            long minute = System.currentTimeMillis() / 1000 / SECONDS_PER_MINUTE;
            int index = (int) (minute % slots.length());
            MinuteStat stat = slots.get(index);
            if (stat == null || stat.minute != minute) {
                MinuteStat fresh = new MinuteStat(minute);
                slots.set(index, fresh);
                stat = fresh;
            }
            stat.requests.incrementAndGet();
            if (status >= 200 && status < 300) {
                stat.success.incrementAndGet();
            } else {
                stat.failed.incrementAndGet();
                // 失败原因分类（状态码维度）：key 是 Integer，盒子是 AtomicLong
                AtomicLong count = stat.failedByStatus.get(status);
                if (count == null) {
                    count = new AtomicLong();
                    AtomicLong existing = stat.failedByStatus.putIfAbsent(status, count);
                    count = existing == null ? count : existing;
                }
                count.incrementAndGet();
            }
            stat.durationSumMs.addAndGet(durationMs);
            stat.durationCount.incrementAndGet();
        }

        /** 最近 {@code minutes} 分钟的聚合视图（窗口与进程生命期取交集，分钟口径粗糙到分）。 */
        JSONObject toJson(int minutes) {
            long nowMinute = System.currentTimeMillis() / 1000 / SECONDS_PER_MINUTE;
            long fromMinute = nowMinute - minutes + 1;
            long requests = 0, success = 0, failed = 0, durationSum = 0, durationCount = 0;
            Map<Integer, Long> failedByStatus = new LinkedHashMap<Integer, Long>();
            for (int i = 0; i < slots.length(); i++) {
                MinuteStat stat = slots.get(i);
                if (stat == null || stat.minute < fromMinute) {
                    continue;
                }
                requests += stat.requests.get();
                success += stat.success.get();
                failed += stat.failed.get();
                durationSum += stat.durationSumMs.get();
                durationCount += stat.durationCount.get();
                for (Map.Entry<Integer, AtomicLong> entry : stat.failedByStatus.entrySet()) {
                    Long sum = failedByStatus.get(entry.getKey());
                    failedByStatus.put(entry.getKey(), (sum == null ? 0L : sum) + entry.getValue().get());
                }
            }
            JSONObject json = new JSONObject(new LinkedHashMap<String, Object>());
            json.put("requests", requests);
            json.put("success", success);
            json.put("failed", failed);
            if (durationCount > 0) {
                json.put("avgDurationMs", durationSum / durationCount);
            }
            if (!failedByStatus.isEmpty()) {
                JSONObject byStatus = new JSONObject(new LinkedHashMap<String, Object>());
                // 状态码降序：占比最大的原因排最前
                List<Map.Entry<Integer, Long>> entries = new ArrayList<Map.Entry<Integer, Long>>(failedByStatus.entrySet());
                entries.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
                for (Map.Entry<Integer, Long> entry : entries) {
                    byStatus.put(String.valueOf(entry.getKey()), entry.getValue());
                }
                json.put("failedByStatus", byStatus);
            }
            return json;
        }
    }

    /** 一分钟的进程级计数（写后仅累加，分钟戳不可变）。 */
    static final class MinuteStat {
        final long minute;
        final AtomicLong requests = new AtomicLong();
        final AtomicLong success = new AtomicLong();
        final AtomicLong failed = new AtomicLong();
        /** 失败的状态码分布（2xx 不记）——"最近失败是什么原因"的分类维度 */
        final ConcurrentHashMap<Integer, AtomicLong> failedByStatus = new ConcurrentHashMap<Integer, AtomicLong>();
        final AtomicLong durationSumMs = new AtomicLong();
        final AtomicLong durationCount = new AtomicLong();

        MinuteStat(long minute) {
            this.minute = minute;
        }
    }

    /** 上游模型维度的成本估算统计（service × upstreamModel）。 */
    static final class UpstreamStat {
        final String service;
        final String model;
        final AtomicLong promptTokens = new AtomicLong();
        final AtomicLong completionTokens = new AtomicLong();
        final AtomicLong cacheWriteTokens = new AtomicLong();
        final AtomicLong cacheReadTokens = new AtomicLong();
        /** 估算金额累计（以 1e-6 为单位的整数，避免浮点累加漂移） */
        final AtomicLong microCostSum = new AtomicLong();
        /** 币种（首次计费时登记；同一模型的单价币种在快照内必然一致） */
        private volatile String currency;

        UpstreamStat(String service, String model) {
            this.service = service;
            this.model = model;
        }

        /** 记一次已定价请求的成本（token 四元组 + 估算金额 + 币种）。 */
        void record(Long promptTokens, Long completionTokens, long cacheWriteTokens,
                    long cacheReadTokens, double cost, String currency) {
            if (promptTokens != null) this.promptTokens.addAndGet(Math.max(0, promptTokens));
            if (completionTokens != null) this.completionTokens.addAndGet(Math.max(0, completionTokens));
            this.cacheWriteTokens.addAndGet(Math.max(0, cacheWriteTokens));
            this.cacheReadTokens.addAndGet(Math.max(0, cacheReadTokens));
            microCostSum.addAndGet(Math.round(cost * 1e6));
            if (currency != null && this.currency == null) {
                this.currency = currency;
            }
        }

        double costSum() {
            return microCostSum.get() / 1e6d;
        }

        JSONObject toJson() {
            JSONObject json = new JSONObject(new LinkedHashMap<String, Object>());
            json.put("service", service);
            json.put("model", model);
            json.put("promptTokens", promptTokens.get());
            json.put("completionTokens", completionTokens.get());
            if (cacheWriteTokens.get() > 0) {
                json.put("cacheWriteTokens", cacheWriteTokens.get());
            }
            if (cacheReadTokens.get() > 0) {
                json.put("cacheReadTokens", cacheReadTokens.get());
            }
            json.put("estimatedCost", Math.round(costSum() * 1e6) / 1e6d);
            json.put("currency", currency);
            return json;
        }
    }

    /** 路由维度的一组计数器。 */
    static final class UsageStat {
        final String api;
        final String model;
        final String service;
        final AtomicLong requests = new AtomicLong();
        final AtomicLong retries = new AtomicLong();
        final AtomicLong upstreamFailures = new AtomicLong();
        final AtomicLong success = new AtomicLong();
        final AtomicLong failed = new AtomicLong();
        final AtomicLong withUsage = new AtomicLong();
        final AtomicLong promptTokens = new AtomicLong();
        final AtomicLong completionTokens = new AtomicLong();
        final AtomicLong cacheWriteTokens = new AtomicLong();
        final AtomicLong cacheReadTokens = new AtomicLong();
        final AtomicLong durationSumMs = new AtomicLong();
        final AtomicLong durationCount = new AtomicLong();
        final AtomicLong durationMaxMs = new AtomicLong();
        final AtomicLong firstByteSumMs = new AtomicLong();
        final AtomicLong firstByteCount = new AtomicLong();
        final AtomicLong bytesOut = new AtomicLong();

        UsageStat(String api, String model, String service) {
            this.api = api;
            this.model = model;
            this.service = service;
        }

        JSONObject toJson() {
            JSONObject json = new JSONObject(new LinkedHashMap<String, Object>());
            json.put("api", api);
            json.put("model", model);
            json.put("service", service);
            json.put("requests", requests.get());
            json.put("success", success.get());
            json.put("failed", failed.get());
            json.put("retries", retries.get());
            json.put("upstreamFailures", upstreamFailures.get());
            long count = durationCount.get();
            if (count > 0) {
                json.put("avgDurationMs", durationSumMs.get() / count);
                json.put("maxDurationMs", durationMaxMs.get());
            }
            long firstByte = firstByteCount.get();
            if (firstByte > 0) {
                json.put("avgFirstByteMs", firstByteSumMs.get() / firstByte);
            }
            json.put("bytesOut", bytesOut.get());
            if (withUsage.get() > 0) {
                json.put("withUsage", withUsage.get());
                json.put("promptTokens", promptTokens.get());
                json.put("completionTokens", completionTokens.get());
                if (cacheWriteTokens.get() > 0) {
                    json.put("cacheWriteTokens", cacheWriteTokens.get());
                }
                if (cacheReadTokens.get() > 0) {
                    json.put("cacheReadTokens", cacheReadTokens.get());
                }
            }
            return json;
        }
    }

    /** 消费者维度的一组计数器。 */
    static final class KeyStat {
        final String api;
        final String keyHash;
        final AtomicLong requests = new AtomicLong();
        final AtomicLong failed = new AtomicLong();

        KeyStat(String api, String keyHash) {
            this.api = api;
            this.keyHash = keyHash;
        }

        JSONObject toJson() {
            JSONObject json = new JSONObject(new LinkedHashMap<String, Object>());
            json.put("api", api);
            json.put("keyHash", keyHash);
            json.put("requests", requests.get());
            json.put("failed", failed.get());
            return json;
        }
    }

    /**
     * 最近请求明细的环形缓冲。写线程（Forwarder 终态收口）与读线程（/admin/logs）并发：
     * 槽位是不可变对象数组，写入先构造后落槽（原子引用数组保证可见性），读时按序号
     * 倒序快照。个别槽位读到旧值只影响"最近性"不影响正确性——这是旁路视图的既定口径。
     */
    static final class RequestLog {
        private final AtomicReferenceArray<Entry> slots;
        /** 递增序号：index = seq % capacity，读侧按 seq 判断先后与是否已被覆盖。 */
        private final AtomicLong sequence = new AtomicLong();

        RequestLog(int capacity) {
            this.slots = new AtomicReferenceArray<Entry>(capacity);
        }

        void record(String api, String model, String keyHash, String service, String upstreamModel,
                    int status, long durationMs, Long promptTokens, Long completionTokens,
                    long cacheWriteTokens, long cacheReadTokens, Double cost) {
            Entry entry = new Entry(System.currentTimeMillis(), api, model, keyHash, service,
                    upstreamModel, status, durationMs, promptTokens, completionTokens,
                    cacheWriteTokens, cacheReadTokens, cost);
            long seq = sequence.incrementAndGet();
            slots.set((int) (seq % slots.length()), entry);
        }

        JSONObject toJson(int limit) {
            long latest = sequence.get();
            int count = (int) Math.min(Math.min(latest, slots.length()), Math.max(0, limit));
            JSONArray items = new JSONArray();
            for (int i = 0; i < count; i++) {
                Entry entry = slots.get((int) ((latest - i) % slots.length()));
                if (entry == null) {
                    continue;
                }
                items.add(entry.toJson());
            }
            JSONObject root = new JSONObject(new LinkedHashMap<String, Object>());
            root.put("total", items.size());
            root.put("items", items);
            return root;
        }
    }

    /** 一条请求明细（写后不可变）。 */
    static final class Entry {
        final long timestamp;
        final String api;
        final String model;
        final String keyHash;
        final String service;
        /** 终态候选发往上游的模型名（计费归因维度；空 = 没到候选） */
        final String upstreamModel;
        final int status;
        final long durationMs;
        final Long promptTokens;
        final Long completionTokens;
        final long cacheWriteTokens;
        final long cacheReadTokens;
        /** 按请求发生时刻的生效单价估算的成本（未定价/无 usage = null） */
        final Double estimatedCost;

        Entry(long timestamp, String api, String model, String keyHash, String service,
              String upstreamModel, int status, long durationMs, Long promptTokens,
              Long completionTokens, long cacheWriteTokens, long cacheReadTokens,
              Double estimatedCost) {
            this.timestamp = timestamp;
            this.api = api;
            this.model = model;
            this.keyHash = keyHash;
            this.service = service;
            this.upstreamModel = upstreamModel;
            this.status = status;
            this.durationMs = durationMs;
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
            this.cacheWriteTokens = cacheWriteTokens;
            this.cacheReadTokens = cacheReadTokens;
            this.estimatedCost = estimatedCost;
        }

        JSONObject toJson() {
            JSONObject json = new JSONObject(new LinkedHashMap<String, Object>());
            json.put("timestamp", timestamp);
            json.put("api", api);
            json.put("model", model);
            json.put("keyHash", keyHash == null ? "" : keyHash);
            json.put("service", service);
            json.put("upstreamModel", upstreamModel);
            json.put("status", status);
            json.put("durationMs", durationMs);
            if (promptTokens != null && completionTokens != null) {
                json.put("promptTokens", promptTokens);
                json.put("completionTokens", completionTokens);
                if (cacheWriteTokens > 0) {
                    json.put("cacheWriteTokens", cacheWriteTokens);
                }
                if (cacheReadTokens > 0) {
                    json.put("cacheReadTokens", cacheReadTokens);
                }
            }
            if (estimatedCost != null) {
                json.put("estimatedCost", Math.round(estimatedCost * 1e6) / 1e6d);
            }
            return json;
        }
    }
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.metrics;

import tech.smartboot.feat.cloud.annotation.Bean;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 上游模型单价快照（供应商名 × 上游模型名 → 按生效时间区间排序的单价版本）。
 * <p>
 * 价格是<b>带生效区间的版本</b>：估算用请求发生时刻落在的区间取价——历史请求按
 * 当时价格记账，未来的调价提前录入后到点自动生效（到点前照旧价）。
 * 区间语义：effectiveFrom 含、effectiveTo 不含；to 为 null = 开放。
 * <p>
 * 成本估算是<b>旁路</b>：数据面终态记账时按快照查询，查不到（未定价/无覆盖区间）
 * 就跳过，绝不影响转发。快照整体替换（volatile 引用）——价格变更保存后经
 * DbConfigReloader 触发刷新；YAML 模式为空快照（无估算）。
 * <p>
 * 价格表由 {@code ConfigBridge} 从 model_prices 表构建，本类不接触持久层——
 * metrics 包保持零 DB 依赖。
 */
@Bean(value = "modelPrices")
public final class ModelPrices {

    /**
     * 一个生效区间的单价（每百万 tokens）。缓存写入/读取价为 null 时按输入单价
     * 估算（近似口径，页面注明）；输入/输出价任一为 null = 该区间未定价（跳过估算）。
     */
    public static final class Price {
        public final double input;
        public final double output;
        public final Double cacheWrite;
        public final Double cacheRead;
        public final String currency;
        /** 生效起点（含），epoch millis */
        public final long fromMillis;
        /** 生效终点（不含）；null = 开放 */
        public final Long toMillis;

        public Price(double input, double output, Double cacheWrite, Double cacheRead,
                     String currency, long fromMillis, Long toMillis) {
            this.input = input;
            this.output = output;
            this.cacheWrite = cacheWrite;
            this.cacheRead = cacheRead;
            this.currency = currency;
            this.fromMillis = fromMillis;
            this.toMillis = toMillis;
        }
    }

    /** model -> 按 fromMillis 升序的版本列表 */
    private volatile Map<String, List<Price>> table = Collections.emptyMap();

    /**
     * 整体替换价格快照。key = service + 不可见分隔符 + 上游模型名
     * （与 {@code UsageMetrics} 的维度拼接同约定，值域不含分隔符）。
     */
    public void replace(Map<String, List<Price>> fresh) {
        Map<String, List<Price>> copy = new LinkedHashMap<String, List<Price>>(fresh.size());
        for (Map.Entry<String, List<Price>> entry : fresh.entrySet()) {
            copy.put(entry.getKey(), Collections.unmodifiableList(
                    new ArrayList<Price>(entry.getValue())));
        }
        this.table = Collections.unmodifiableMap(copy);
    }

    /**
     * 估算一次请求的成本：取 timestamp 落在的生效区间，按 token 四元组计价。
     * 无覆盖区间 / 未定价返回 null。tokens 口径：
     * totalInput 含缓存部分；cacheWrite/cacheRead 是其中的细分。
     */
    public Double estimate(String service, String upstreamModel, long timestampMillis,
                            long totalInput, long output, long cacheWrite, long cacheRead) {
        Price price = priceAt(service, upstreamModel, timestampMillis);
        if (price == null) {
            return null;
        }
        double writePrice = price.cacheWrite != null ? price.cacheWrite : price.input;
        double readPrice = price.cacheRead != null ? price.cacheRead : price.input;
        long plainInput = Math.max(0, totalInput - cacheWrite - cacheRead);
        return plainInput / 1_000_000d * price.input
                + cacheWrite / 1_000_000d * writePrice
                + cacheRead / 1_000_000d * readPrice
                + output / 1_000_000d * price.output;
    }

    /**
     * 该模型的币种（timestamp 落在的区间；未定价返回 null）。
     */
    public String currencyOf(String service, String upstreamModel, long timestampMillis) {
        Price price = priceAt(service, upstreamModel, timestampMillis);
        return price == null ? null : price.currency;
    }

    private Price priceAt(String service, String upstreamModel, long timestampMillis) {
        List<Price> versions = table.get(service + SEP + upstreamModel);
        if (versions == null) {
            return null;
        }
        for (int i = versions.size() - 1; i >= 0; i--) {
            Price price = versions.get(i);
            if (price.fromMillis <= timestampMillis
                    && (price.toMillis == null || timestampMillis < price.toMillis)) {
                return price;
            }
        }
        return null;
    }

    /** 快照模型数（状态视图用）。 */
    public int size() {
        return table.size();
    }

    /** 不可见分隔符：service/model 名都不含它（与 UsageMetrics 的维度拼接同约定）。 */
    private static final String SEP = "\u0001";
}

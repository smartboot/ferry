/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.metrics;

import tech.smartboot.feat.cloud.annotation.Bean;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 上游模型单价快照（供应商名 × 上游模型名 → 单价，每百万 tokens 口径）。
 * <p>
 * 成本估算是<b>旁路</b>：数据面终态记账时按快照查询，查不到（未定价）就跳过，
 * 绝不影响转发。快照整体替换（volatile 引用）——单价变更保存后经
 * DbConfigReloader 触发刷新，新请求立即按新价估算；YAML 模式为空快照
 * （无单价来源，估算恒为"未定价"）。
 * <p>
 * 价格表由 {@code ConfigBridge} 从 models 表构建（目录条目的
 * input/output/currency），本类不接触持久层——metrics 包保持零 DB 依赖。
 */
@Bean(value = "modelPrices")
public final class ModelPrices {

    /** 一个已定价模型的单价（每百万 tokens）。double 精度对估算足够。 */
    public static final class Price {
        public final double input;
        public final double output;
        public final String currency;

        public Price(double input, double output, String currency) {
            this.input = input;
            this.output = output;
            this.currency = currency;
        }
    }

    private volatile Map<String, Price> table = Collections.emptyMap();

    /**
     * 整体替换价格快照。key = service + 不可见分隔符 + 上游模型名
     * （与 {@code UsageMetrics} 的维度拼接同约定，值域不含分隔符）。
     */
    public void replace(Map<String, Price> fresh) {
        this.table = Collections.unmodifiableMap(new LinkedHashMap<String, Price>(fresh));
    }

    /**
     * 估算一次请求的成本（tokens × 每百万单价）。未定价返回 null。
     */
    public Double estimate(String service, String upstreamModel, long promptTokens, long completionTokens) {
        Price price = table.get(service + SEP + upstreamModel);
        if (price == null) {
            return null;
        }
        return promptTokens / 1_000_000d * price.input + completionTokens / 1_000_000d * price.output;
    }

    /**
     * 该供应商名下模型的币种（价格表里第一处命中；未定价供应商返回 null）。
     */
    public String currencyOf(String service, String upstreamModel) {
        Price price = table.get(service + SEP + upstreamModel);
        return price == null ? null : price.currency;
    }

    /** 快照条目数（状态视图用）。 */
    public int size() {
        return table.size();
    }

    private static final String SEP = "\u0001";
}


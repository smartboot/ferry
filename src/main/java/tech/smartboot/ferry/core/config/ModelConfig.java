/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

import java.util.Collections;
import java.util.List;

/**
 * 一个模型 API：客户端请求里写的 {@code model} 名，下挂一个变体池
 * （同一模型可由多个 provider 提供，见 {@link VariantConfig}）。
 * <p>
 * 路由策略与降级链都配在模型上——对标阿里云 AI 网关"Model API 绑定多个服务"的做法。
 * 语义别名（auto 之类）不是特殊机制：它就是一个变体池随便配的普通模型条目。
 */
public final class ModelConfig {
    private final String name;
    /**
     * 变体排序策略：weight / cost-first / latency-first / canary / priority。
     */
    private final String strategy;
    /**
     * 变体池全部失败后依次尝试的**模型名**（每个会解析出自己的变体池），最多 3 跳。
     */
    private final List<String> fallback;
    private final List<VariantConfig> variants;

    public ModelConfig(String name, String strategy, List<String> fallback, List<VariantConfig> variants) {
        this.name = name;
        this.strategy = strategy;
        this.fallback = Collections.unmodifiableList(fallback);
        this.variants = Collections.unmodifiableList(variants);
    }

    public String name() {
        return name;
    }

    public String strategy() {
        return strategy;
    }

    public List<String> fallback() {
        return fallback;
    }

    public List<VariantConfig> variants() {
        return variants;
    }

    @Override
    public String toString() {
        return name;
    }
}

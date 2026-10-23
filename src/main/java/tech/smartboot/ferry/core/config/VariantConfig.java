/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

/**
 * 模型 API 的一个变体：这个模型由哪家 provider 用哪个真实模型名提供。
 * <p>
 * 对标阿里云 AI 网关的"模型 API - 绑定服务"关系。权重天然是变体属性——
 * 同一家对同一模型也可以按渠道给不同权重。
 * <p>
 * 价格 / cost-first 策略是 M3 计量的事，M1 主流程不引入（docs/09 §9.1）。
 */
public final class VariantConfig {
    private final ProviderConfig provider;
    /**
     * 发给上游的真实模型名。请求体里的 {@code model} 会被改写成它。
     */
    private final String upstreamModel;
    private final int weight;

    public VariantConfig(ProviderConfig provider, String upstreamModel, int weight) {
        this.provider = provider;
        this.upstreamModel = upstreamModel;
        this.weight = weight;
    }

    public ProviderConfig provider() {
        return provider;
    }

    public String upstreamModel() {
        return upstreamModel;
    }

    public int weight() {
        return weight;
    }

    @Override
    public String toString() {
        return provider.name() + '/' + upstreamModel;
    }
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

/**
 * 模型条目的一个变体：这个模型由哪个服务用哪个真实模型名提供、分多少流量。
 * <p>
 * 对标阿里云"一个模型名关联多个服务"。权重天然是变体属性——
 * 同一家对同一模型也可以按渠道给不同权重。
 */
public final class VariantConfig {
    private final ServiceConfig service;
    /**
     * 发给上游的真实模型名。请求体里的 {@code model} 会被改写成它。
     */
    private final String upstreamModel;
    private final int weight;

    public VariantConfig(ServiceConfig service, String upstreamModel, int weight) {
        this.service = service;
        this.upstreamModel = upstreamModel;
        this.weight = weight;
    }

    public ServiceConfig service() {
        return service;
    }

    public String upstreamModel() {
        return upstreamModel;
    }

    public int weight() {
        return weight;
    }

    @Override
    public String toString() {
        return service.name() + '/' + upstreamModel;
    }
}

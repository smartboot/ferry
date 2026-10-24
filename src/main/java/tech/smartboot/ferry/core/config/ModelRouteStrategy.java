/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

/**
 * ModelAPI 中的路由策略
 */
public final class ModelRouteStrategy {
    private final String provider;
    /**
     * 发给上游的真实模型名。请求体里的 {@code model} 会被改写成它。
     */
    private final String upstreamModel;
    private final int weight;

    public ModelRouteStrategy(String provider, String upstreamModel, int weight) {
        this.provider = provider;
        this.upstreamModel = upstreamModel;
        this.weight = weight;
    }

    public String getProvider() {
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
        return provider + '/' + upstreamModel;
    }
}

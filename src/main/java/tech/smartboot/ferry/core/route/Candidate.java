/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.route;

import tech.smartboot.ferry.core.config.ProviderConfig;
import tech.smartboot.ferry.core.config.VariantConfig;

/**
 * 一个可执行的选路结果：把请求打到哪个 provider 的哪个真实模型上。
 * <p>
 * 客户端看到的 {@code model} 与这里发给上游的 {@code upstreamModel} 可以不同——
 * 这正是"业务只认语义、网关认厂商"的落点。权重来自变体声明
 * （{@link VariantConfig}），选路时直接读候选，不再回头查 provider。
 */
public final class Candidate {
    private final ProviderConfig provider;
    private final String upstreamModel;
    private final int weight;

    public Candidate(ProviderConfig provider, String upstreamModel, int weight) {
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

    /**
     * 选路后的身份：同一 provider 的不同模型是不同的候选，延迟统计也要分开算。
     */
    public String key() {
        return provider.name() + '|' + upstreamModel;
    }

    @Override
    public String toString() {
        return provider.name() + '/' + upstreamModel;
    }
}

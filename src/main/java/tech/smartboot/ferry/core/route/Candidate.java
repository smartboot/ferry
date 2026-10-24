/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.route;

import tech.smartboot.ferry.core.config.ServiceConfig;
import tech.smartboot.ferry.core.config.ModelRouteStrategy;

/**
 * 一个可执行的选路结果：把请求打到哪个服务的哪个真实模型上。
 * <p>
 * 客户端请求的 {@code model} 与这里发给上游的 {@code upstreamModel} 可以不同——
 * 这正是"业务只认模型名、网关认厂商"的落点。权重来自变体声明
 * （{@link ModelRouteStrategy}），选路时直接读候选，不再回头查服务。
 */
public final class Candidate {
    private final ServiceConfig service;
    private final String upstreamModel;
    private final int weight;

    public Candidate(ServiceConfig service, String upstreamModel, int weight) {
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

    /**
     * 选路后的身份：同一服务的不同模型是不同的候选。
     */
    public String key() {
        return service.name() + '|' + upstreamModel;
    }

    @Override
    public String toString() {
        return service.name() + '/' + upstreamModel;
    }
}

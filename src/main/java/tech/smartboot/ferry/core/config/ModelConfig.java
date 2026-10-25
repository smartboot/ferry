/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

import java.util.Collections;
import java.util.List;

/**
 * 模型 API 里的一个模型条目：客户端请求体里的 {@code model} 与 {@code name}
 * **精确匹配**后命中，候选就是它的变体池（一个模型名可由多个服务提供）。
 */
public final class ModelConfig {
    private final String name;
    private final List<RouteStrategy> strategies;

    public ModelConfig(String name, List<RouteStrategy> strategies) {
        this.name = name;
        this.strategies = Collections.unmodifiableList(strategies);
    }

    public String name() {
        return name;
    }

    /**
     * 变体池：一个模型名可由多个服务提供，每条是一个候选
     */
    public List<RouteStrategy> variants() {
        return strategies;
    }
}

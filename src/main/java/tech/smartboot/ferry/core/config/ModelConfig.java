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
    private final List<ModelRouteStrategy> variants;

    public ModelConfig(String name, List<ModelRouteStrategy> variants) {
        this.name = name;
        this.variants = Collections.unmodifiableList(variants);
    }

    public String name() {
        return name;
    }

    public List<ModelRouteStrategy> variants() {
        return variants;
    }

    @Override
    public String toString() {
        return name;
    }
}

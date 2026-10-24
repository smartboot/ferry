/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

import java.util.Collections;
import java.util.List;

/**
 * 模型 API 的兜底目标（阿里云 Fallback 策略的一条）：打到哪个服务、用哪个模型名。
 * <p>
 * {@code model} 为空表示沿用客户端请求的模型名——和变体的省略语义一致。
 * 允许复用同一服务（配不同模型名）。
 */
public final class FallbackConfig {
    private final ServiceConfig service;
    /**
     * 发给上游的真实模型名；空串 = 沿用请求命中的模型条目名。
     */
    private final String model;

    public FallbackConfig(ServiceConfig service, String model) {
        this.service = service;
        this.model = model == null ? "" : model;
    }

    public ServiceConfig service() {
        return service;
    }

    public String model() {
        return model;
    }

    @Override
    public String toString() {
        return service.name() + '/' + (model.isEmpty() ? "*" : model);
    }
}

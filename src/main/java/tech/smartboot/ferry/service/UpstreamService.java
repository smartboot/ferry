/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.service;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.ferry.config.UpstreamConfig;
import tech.smartboot.ferry.controller.dataplane.ConfigCenter;

/**
 * 上游服务：按 provider 名称解析当前生效的上游配置（数据面的 provider 查表入口）。
 * <p>
 * 只做"provider 名 → 配置"的解析，不承载转发：候选顺序由路由策略决定（权重主选、
 * 失败降级），转发状态机留在 {@code DataPlaneController}。配置换代后本类立即解析到
 * 新一代快照（{@link ConfigCenter} 整体替换当前快照）。
 * <p>
 * 装配：{@code @Bean("upstreamService")}，按字段名注入 {@code configCenter}。
 */
@Bean(value = "upstreamService")
public final class UpstreamService {

    /** 当前生效配置快照的唯一来源 */
    @Autowired
    private ConfigCenter configCenter;

    /**
     * 按 provider 名取当前生效的配置（协议、根地址、密钥、超时、并发）；provider 不存在时返回 null。
     */
    public UpstreamConfig config(String provider) {
        return configCenter.current().services().get(provider);
    }

    /**
     * 配置是否已装载就绪。
     */
    public boolean isReady() {
        return configCenter != null && configCenter.isReady();
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setConfigCenter(ConfigCenter configCenter) {
        this.configCenter = configCenter;
    }
}

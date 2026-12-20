/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.service;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.ferry.config.UpstreamConfig;
import tech.smartboot.ferry.upstream.UpstreamClient;
import tech.smartboot.ferry.upstream.UpstreamClientManager;

/**
 * 上游服务：按 provider 名称解析当前生效的上游配置与连接（数据面的 provider 查表入口）。
 * <p>
 * 只做"provider 名 → 配置/连接"的解析，不承载转发编排：候选顺序由路由策略决定（权重主选、
 * 失败降级），转发状态机（重试切换、流式/缓冲中继、跨协议接线、响应回写、终态记账、连接/进程
 * 级取消）留在 {@code DataPlaneController}。热更新换代后本类立即解析到新一代连接与配置
 * （{@link UpstreamClientManager} 原子替换连接映射，旧代在途请求排干收尾）。
 * <p>
 * 装配：{@code @Bean("upstreamService")}，按字段名注入 {@link UpstreamClientManager}。
 */
@Bean(value = "upstreamService")
public final class UpstreamService {

    /**
     * 上游连接池管理者：provider 名 → 当前生效连接的唯一来源。
     */
    @Autowired
    private UpstreamClientManager upstreamClientManager;

    /**
     * 按 provider 名取当前生效的连接客户端；未就绪或 provider 不存在时返回 null。
     */
    public UpstreamClient client(String provider) {
        if (upstreamClientManager == null) {
            return null;
        }
        return upstreamClientManager.client(provider);
    }

    /**
     * 按 provider 名取当前生效的配置（协议、根地址、密钥、超时、并发）；provider 不存在时返回 null。
     */
    public UpstreamConfig config(String provider) {
        UpstreamClient client = client(provider);
        return client == null ? null : client.service();
    }

    /**
     * 上游连接池是否就绪（与当前配置快照同代）。
     */
    public boolean isReady() {
        return upstreamClientManager != null && upstreamClientManager.isReady();
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setUpstreamClientManager(UpstreamClientManager upstreamClientManager) {
        this.upstreamClientManager = upstreamClientManager;
    }
}

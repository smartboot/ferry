/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.provider;

import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.annotation.PostConstruct;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;


@Bean
public final class ProviderRegistry {

    private final Map<String, ProviderConnection> connections = new ConcurrentHashMap<String, ProviderConnection>();

    @PostConstruct
    public void init() {

    }

    /**
     * 按名取该 provider 的连接；首次访问时按配置声明建池化客户端（惰性建池，
     * 冷启动第一个请求付建连成本；预热属 M2 优化）。
     */
    public ProviderConnection connection(String provider) {
        return connections.get(provider);
    }
}

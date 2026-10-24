/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.provider;

import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.ferry.core.config.ServiceConfig;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Provider 连接的唯一持有者：service 名 -&gt; {@link ServiceConnection}。
 * 转发引擎（{@code ChatProxy}）拿到选路结论（{@code Candidate} 携带 {@code ServiceConfig}）
 * 后，经 {@link #connection(ServiceConfig)} 按名取连接、再取 {@code HttpClient} 发请求。
 * <p>
 * 为什么在 map 而不在 {@code ServiceConfig} 里：配置是纯快照（不持有连接，可裸测），
 * 连接是活资源（线程组 + 连接池 + 退役语义），两者生命周期不同——集中在本类，
 * M2 热加载的"按新一代配置重建、旧连接等在途收尾再淘汰"才有唯一的编排地
 * （M1 配置进程内不变，map 只增不减）。
 * <p>
 * 键用 service 名：同 base-url 的两个 service 也各有各的池与超时参数。
 */
@Bean
public final class ServiceRegistry {

    private final Map<String, ServiceConnection> connections = new ConcurrentHashMap<String, ServiceConnection>();

    /**
     * 按名取该 service 的连接；首次访问时按配置声明建池化客户端（惰性建池，
     * 冷启动第一个请求付建连成本；预热属 M2 优化）。
     */
    public ServiceConnection connection(ServiceConfig service) {
        ServiceConnection connection = connections.get(service.name());
        if (connection != null) {
            return connection;
        }
        return connections.computeIfAbsent(service.name(), name -> new ServiceConnection(service));
    }
}

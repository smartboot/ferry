/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.provider;

import tech.smartboot.feat.core.client.HttpClient;
import tech.smartboot.feat.core.client.HttpPost;
import tech.smartboot.feat.core.common.FeatUtils;
import tech.smartboot.ferry.core.config.ServiceConfig;

/**
 * 一个 service 的"配置 + 连接"配对：按 {@link ServiceConfig} 的声明建出池化的
 * {@link HttpClient}（连接跨请求复用，{@code max-concurrency} 即该 service 的连接数上限，
 * 见 ADR-0008）。构造时经 {@link UpstreamIo#tuning} 注入共享线程组、超时与连接上限。
 * <p>
 * 职责边界：{@code ServiceConfig} 只描述"怎么连"（不可变快照），本类持有"真的在连"
 * （活资源）——M2 热加载换配置时，替换的是新一代 {@code ServiceConnection}，
 * 旧实例等在途请求收尾再退役，退役编排归 {@link ServiceRegistry}。
 */
public final class ServiceConnection {
    private final ServiceConfig service;
    private final HttpClient client;

    ServiceConnection(ServiceConfig service) {
        this.service = service;
        HttpClient created = new HttpClient(service.baseUrl());
        UpstreamIo.tuning(service).accept(created.options());
        this.client = created;
    }

    /**
     * 消息转发用的池化客户端。返回实例跨请求共享，调用方只发起请求、不碰生命周期。
     */
    public HttpPost client() {
        return client.post().header(header -> {
            if (FeatUtils.isNotBlank(service.apiKey())) {
                header.set("Authorization", "Bearer " + service.apiKey());
            }
        });
    }

    public ServiceConfig service() {
        return service;
    }
}

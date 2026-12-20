/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.dataplane;

/**
 * 一次转发的请求级元信息，由入口层（DataPlaneController）产生，随请求贯穿转发过程：
 * <ul>
 *   <li>归因维度：{@code api} 入口名、{@code model} 公开模型名、{@code keyHash} 消费者指纹；</li>
 *   <li>协议维度：{@code clientProtocol} 入口协议 + {@code clientEndpoint} 客户端端点——
 *       转发层按候选的上游协议逐个接线（同协议透传 / 跨协议适配）。</li>
 * </ul>
 */
public final class RequestInfo {
    private final String api;
    private final String model;
    private final String keyHash;
    private final String clientProtocol;
    private final String clientEndpoint;

    public RequestInfo(String api, String model, String keyHash,
                       String clientProtocol, String clientEndpoint) {
        this.api = api;
        this.model = model;
        this.keyHash = keyHash;
        this.clientProtocol = clientProtocol;
        this.clientEndpoint = clientEndpoint;
    }

    public String api() {
        return api;
    }

    public String model() {
        return model;
    }

    public String keyHash() {
        return keyHash;
    }

    public String clientProtocol() {
        return clientProtocol;
    }

    public String clientEndpoint() {
        return clientEndpoint;
    }
}

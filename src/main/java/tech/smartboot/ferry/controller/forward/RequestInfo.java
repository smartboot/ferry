/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.forward;

/**
 * 一次转发的请求级元信息，由入口层（ModelApiHandler）产生，随请求贯穿转发层：
 * <ul>
 *   <li>归因维度：{@code api} 入口名、{@code model} 公开模型名、{@code keyHash} 消费者指纹；</li>
 *   <li>协议维度：{@code clientProtocol} 入口协议 + {@code clientEndpoint} 客户端端点——
 *       转发层按候选的上游协议逐个接线（同协议透传 / 跨协议适配）；</li>
 *   <li>准入租约：{@code releaseHook}（可空），转发层在唯一终态出口调它。入口层不需要
 *       自己跟踪请求何时结束。</li>
 * </ul>
 */
public final class RequestInfo {
    private final String api;
    private final String model;
    private final String keyHash;
    private final String clientProtocol;
    private final String clientEndpoint;
    private final Runnable releaseHook;

    public RequestInfo(String api, String model, String keyHash,
                       String clientProtocol, String clientEndpoint, Runnable releaseHook) {
        this.api = api;
        this.model = model;
        this.keyHash = keyHash;
        this.clientProtocol = clientProtocol;
        this.clientEndpoint = clientEndpoint;
        this.releaseHook = releaseHook;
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

    /**
     * 幂等释放准入租约（无租约时是空操作）。
     */
    public void release() {
        if (releaseHook != null) {
            releaseHook.run();
        }
    }
}

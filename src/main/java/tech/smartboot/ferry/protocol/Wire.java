/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.protocol;

/**
 * 协议接线表：客户端（入口协议 × 客户端端点）+ 上游协议 → 上游端点。
 * 同协议映射是透明代理；跨协议映射是 Protocol Adapter 的落点（消息转换见
 * {@code protocol.adapter} 包）。
 */
public final class Wire {
    private Wire() {
    }

    /**
     * 客户端端点 → 目标上游协议的端点。
     *
     * @param clientProtocol 入口协议（{@link Protocol#OPENAI} / {@link Protocol#ANTHROPIC}）
     * @param clientEndpoint  客户端端点（去掉 base-path 后的路径，如 {@code /v1/chat/completions}）
     * @param upstreamProtocol 上游服务协议
     * @throws IllegalArgumentException 该组合没有对应端点（如 anthropic 客户端的
     *                               {@code /v1/embeddings} 指向 anthropic 上游——协议本身没有这个 API）
     */
    public static String upstreamEndpoint(String clientProtocol, String clientEndpoint, String upstreamProtocol) {
        if (Protocol.isAnthropic(upstreamProtocol)) {
            // anthropic 上游只有 /v1/messages
            if (Protocol.isAnthropic(clientProtocol)) {
                return Protocol.EP_MESSAGES;
            }
            if ("/v1/chat/completions".equals(clientEndpoint)) {
                return Protocol.EP_MESSAGES;
            }
            throw new IllegalArgumentException("OpenAI 端点 " + clientEndpoint
                    + " 无法映射到 Anthropic Messages 协议（只有 chat/completions 可转换）");
        }
        // openai 上游
        if (Protocol.isAnthropic(clientProtocol)) {
            if ("/v1/messages".equals(clientEndpoint)) {
                return Protocol.EP_CHAT_COMPLETIONS;
            }
            throw new IllegalArgumentException("Anthropic 端点 " + clientEndpoint
                    + " 无法映射到 OpenAI 协议（只有 /v1/messages 可转换）");
        }
        if ("/v1/chat/completions".equals(clientEndpoint)) {
            return Protocol.EP_CHAT_COMPLETIONS;
        }
        if ("/v1/completions".equals(clientEndpoint)) {
            return Protocol.EP_COMPLETIONS;
        }
        if ("/v1/embeddings".equals(clientEndpoint)) {
            return Protocol.EP_EMBEDDINGS;
        }
        throw new IllegalArgumentException("未知 OpenAI 端点: " + clientEndpoint);
    }

    /**
     * 是否跨协议（需要 Adapter）。
     */
    public static boolean crossProtocol(String clientProtocol, String upstreamProtocol) {
        return Protocol.isAnthropic(clientProtocol) != Protocol.isAnthropic(upstreamProtocol);
    }
}

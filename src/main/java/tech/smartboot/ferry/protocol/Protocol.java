/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.protocol;

/**
 * 协议标识与 Anthropic Messages 协议的常量。
 * <p>
 * 协议在配置里出现在两处，是两个独立维度（ADR-010）：
 * {@code model-apis[].protocol} 是客户端入口协议，{@code services[].protocol} 是上游协议。
 * 两者相同走透明代理；不同走 Protocol Adapter（见 {@code protocol.adapter} 包）。
 */
public final class Protocol {
    /** OpenAI 兼容协议（客户端入口与上游驱动同名）。 */
    public static final String OPENAI = "openai";
    /** Anthropic Messages 协议。 */
    public static final String ANTHROPIC = "anthropic";

    /**
     * Anthropic Messages 端点。上游 base-url 写到根地址（如 {@code https://api.anthropic.com}），
     * 端点路径由这里拼——与 OpenAI "base-url 写到 /v1" 的约定不同，以官方 API 布局为准。
     */
    public static final String EP_MESSAGES = "/v1/messages";
    /** Anthropic 模型列表端点。 */
    public static final String EP_ANT_MODELS = "/v1/models";

    /**
     * OpenAI 兼容上游端点（相对 base-url，base-url 约定写到 /v1 层）。三个端点共用一套
     * 连接配置（超时/并发上限），各自持有独立连接池。
     */
    public static final String EP_CHAT_COMPLETIONS = "/chat/completions";
    public static final String EP_COMPLETIONS = "/completions";
    public static final String EP_EMBEDDINGS = "/embeddings";

    /** Anthropic 要求的版本头。 */
    public static final String ANTHROPIC_VERSION = "2023-06-01";

    private Protocol() {
    }

    public static boolean isAnthropic(String protocol) {
        return ANTHROPIC.equals(protocol);
    }

    /**
     * 配置校验用：支持的协议名。
     */
    public static boolean supported(String protocol) {
        return OPENAI.equals(protocol) || ANTHROPIC.equals(protocol);
    }
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.protocol;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 协议标识、客户端入口端点集合与 Anthropic Messages 协议的常量。
 * <p>
 * 协议在配置里出现在两处，是两个独立维度（ADR-010）：
 * {@code model-apis[].protocol} 是客户端入口协议，{@code services[].protocol} 是上游协议。
 * 两者相同走透明代理；不同走 Protocol Adapter（见 {@code protocol.adapter} 包）。
 * <p>
 * "每种入口协议开放哪些端点"在这里只有一份：路由注册（DataPlaneController）、
 * 端点分发校验（DataPlaneController）、接线映射（{@link Wire}）都从这取——
 * 加新端点（如 /v1/responses）只改这里。
 */
public final class Protocol {
    /** OpenAI 兼容协议（客户端入口与上游驱动同名）。 */
    public static final String OPENAI = "openai";
    /** Anthropic Messages 协议。 */
    public static final String ANTHROPIC = "anthropic";

    // ------------------------------------------------------------------ 客户端入口端点（base-path 之后的完整路径）

    /** 客户端 chat/completions 端点（openai 入口）。 */
    public static final String CEP_CHAT = "/v1/chat/completions";
    /** 客户端 completions 端点（openai 入口，传统补全）。 */
    public static final String CEP_COMPLETIONS = "/v1/completions";
    /** 客户端 embeddings 端点（openai 入口）。 */
    public static final String CEP_EMBEDDINGS = "/v1/embeddings";
    /** 客户端模型列表端点（两种入口协议共用，GET，本地返回不走转发）。 */
    public static final String CEP_MODELS = "/v1/models";

    /**
     * Anthropic Messages 端点。上游 base-url 写到根地址（如 {@code https://api.anthropic.com}），
     * 端点路径由这里拼——与 OpenAI "base-url 写到 /v1" 的约定不同，以官方 API 布局为准。
     * Anthropic 入口协议的客户端 messages 端点与它同路径。
     */
    public static final String EP_MESSAGES = "/v1/messages";

    private static final List<String> OPENAI_CLIENT_ENDPOINTS = Collections.unmodifiableList(Arrays.asList(
            CEP_CHAT, CEP_COMPLETIONS, CEP_EMBEDDINGS, CEP_MODELS));
    private static final List<String> ANTHROPIC_CLIENT_ENDPOINTS = Collections.unmodifiableList(Arrays.asList(
            EP_MESSAGES, CEP_MODELS));

    /**
     * 入口协议开放的客户端端点集合（路由注册与端点校验共用的单一事实源）。
     */
    public static List<String> clientEndpoints(String protocol) {
        return isAnthropic(protocol) ? ANTHROPIC_CLIENT_ENDPOINTS : OPENAI_CLIENT_ENDPOINTS;
    }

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

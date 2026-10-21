/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.provider;

import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.ai.chat.ChatOptions;
import tech.smartboot.feat.ai.chat.provider.Provider;
import tech.smartboot.feat.ai.chat.provider.openai.OpenAiProvider;
import tech.smartboot.ferry.core.config.ProviderConfig;

import java.util.function.Consumer;

/**
 * 配置 -> feat-ai {@link Provider}。
 * <p>
 * 上游协议差异交给 feat-ai：同一条 {@code ChatOptions}，换 spec 就换实现，
 * 网关这边不需要知道 OpenAI 用 {@code /chat/completions}、Anthropic 用 {@code /v1/messages}。
 * <p>
 * M1 只接 {@code spec: openai}。原因不是 feat-ai 不支持 Anthropic，而是网关这边
 * <b>请求体是整包透传的 OpenAI 结构</b>（为了不丢 tool_calls / 多模态 parts），
 * 直接丢给 Anthropic 的 {@code /v1/messages} 一定 400。要接 Anthropic 得先做
 * OpenAI -> Anthropic 的消息体映射，那是 M2 的活（docs/03 §3.5）。
 */
public final class ProviderFactory {

    private ProviderFactory() {
    }

    /**
     * @param config        provider 配置（base-url / api-key / 超时）
     * @param upstreamModel 改写后的真实模型名
     * @param extraBody     客户端原始参数（含 messages / tools / temperature ...），原样透传
     */
    public static Provider create(ProviderConfig config, String upstreamModel, Consumer<JSONObject> extraBody) {
        if (!"openai".equals(config.spec())) {
            throw new UnsupportedOperationException("M1 只支持 spec: openai，当前 provider " + config.name()
                    + " 是 " + config.spec());
        }
        ChatOptions options = new ChatOptions()
                .baseUrl(config.baseUrl())
                .apiKey(config.apiKey())
                .model(upstreamModel)
                .httpOptions(UpstreamIo.tuning(config))
                .extraBody(extraBody);
        return new OpenAiProvider(options);
    }
}

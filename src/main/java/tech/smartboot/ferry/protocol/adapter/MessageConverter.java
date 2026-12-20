/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.protocol.adapter;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.ferry.protocol.Protocol;

import java.nio.charset.Charset;

/**
 * Anthropic Messages ↔ OpenAI Chat Completions 的语义转换（非流式部分）。
 * <p>
 * 覆盖：文本消息（string 与 blocks 数组）、system、max_tokens、temperature、top_p、
 * stop 序列、usage 映射、finish_reason ↔ stop_reason 映射。
 * <p>
 * **明确不转换**（抛 {@link ConversionException}，ADR-010：不得静默丢弃关键语义）：
 * 工具调用（tools / tool_choice / tool_use / tool_result 块 / parallel_tool_calls）、
 * 图像与多模态内容块、结构化输出（response_format）、logprobs、多候选（n &gt; 1）、
 * Anthropic thinking、top_k（OpenAI 无对应字段）。
 * 需要这些语义时把客户端入口与上游配成同协议（透明代理路径原样透传）。
 * <p>
 * 纯静态、无状态，可裸测。
 */
public final class MessageConverter {
    /** OpenAI 客户端请求没有 max_tokens 时给 Anthropic 的兜底值（Anthropic 必填）。 */
    public static final int DEFAULT_MAX_TOKENS = 4096;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private MessageConverter() {
    }

    // ------------------------------------------------------------------ 请求：anthropic -> openai

    /**
     * Anthropic Messages 请求 → OpenAI chat/completions 请求。model 已是上游模型名。
     */
    public static JSONObject openAiRequestFromAnthropic(JSONObject anthropic, String upstreamModel) {
        reject(anthropic.containsKey("tools"), "tools / 工具调用暂不支持跨协议转换");
        reject(anthropic.containsKey("tool_choice"), "tool_choice 暂不支持跨协议转换");
        reject(anthropic.containsKey("thinking"), "thinking 暂不支持跨协议转换");
        reject(anthropic.containsKey("top_k"), "top_k 在 OpenAI 协议没有对应字段");
        reject(anthropic.containsKey("metadata"), "metadata 暂不支持跨协议转换");

        JSONObject openai = new JSONObject();
        openai.put("model", upstreamModel);

        JSONArray messages = new JSONArray();
        String system = flattenSystem(anthropic.get("system"));
        if (system != null) {
            JSONObject systemMessage = new JSONObject();
            systemMessage.put("role", "system");
            systemMessage.put("content", system);
            messages.add(systemMessage);
        }
        JSONArray source = anthropic.getJSONArray("messages");
        if (source != null) {
            for (int i = 0; i < source.size(); i++) {
                JSONObject message = source.getJSONObject(i);
                messages.add(openAiMessage(message));
            }
        }
        openai.put("messages", messages);

        Integer maxTokens = anthropic.getInteger("max_tokens");
        if (maxTokens != null) {
            openai.put("max_tokens", maxTokens);
        }
        copyIfPresent(anthropic, openai, "temperature");
        copyIfPresent(anthropic, openai, "top_p");
        JSONArray stopSequences = anthropic.getJSONArray("stop_sequences");
        if (stopSequences != null && !stopSequences.isEmpty()) {
            openai.put("stop", stopSequences);
        }
        if (anthropic.containsKey("stream")) {
            openai.put("stream", anthropic.getBooleanValue("stream"));
        }
        return openai;
    }

    private static String flattenSystem(Object system) {
        if (system == null) {
            return null;
        }
        if (system instanceof String) {
            return (String) system;
        }
        // system 数组形态：[{type: text, text: "..."}]
        JSONArray blocks = (JSONArray) system;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < blocks.size(); i++) {
            JSONObject block = blocks.getJSONObject(i);
            reject(!"text".equals(block.getString("type")), "system 块类型必须是 text");
            sb.append(block.getString("text"));
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /**
     * Anthropic message（role + content string/blocks）→ OpenAI message。
     */
    private static JSONObject openAiMessage(JSONObject anthropicMessage) {
        String role = anthropicMessage.getString("role");
        reject(!"user".equals(role) && !"assistant".equals(role),
                "Anthropic messages 的 role 只能是 user/assistant，实际: " + role);
        JSONObject openaiMessage = new JSONObject();
        openaiMessage.put("role", role);
        openaiMessage.put("content", flattenContent(anthropicMessage.get("content")));
        return openaiMessage;
    }

    /**
     * Anthropic content（string 或 [{type: text, text}]）→ OpenAI content string。
     * 只接受文本块——图像等块明确拒绝。
     */
    private static String flattenContent(Object content) {
        if (content == null) {
            return "";
        }
        if (content instanceof String) {
            return (String) content;
        }
        JSONArray blocks = (JSONArray) content;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < blocks.size(); i++) {
            JSONObject block = blocks.getJSONObject(i);
            String type = block.getString("type");
            if ("text".equals(type)) {
                sb.append(block.getString("text"));
            } else {
                throw new ConversionException("内容块类型 " + type + " 暂不支持跨协议转换（仅支持文本）");
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 请求：openai -> anthropic

    /**
     * OpenAI chat/completions 请求 → Anthropic Messages 请求。
     */
    public static JSONObject anthropicRequestFromOpenAi(JSONObject openai, String upstreamModel) {
        reject(openai.containsKey("tools") || openai.containsKey("functions"),
                "tools / 函数调用暂不支持跨协议转换");
        reject(openai.containsKey("tool_choice") || openai.containsKey("function_call"),
                "tool_choice 暂不支持跨协议转换");
        reject(openai.containsKey("response_format"), "response_format 暂不支持跨协议转换");
        reject(openai.containsKey("logprobs") || openai.containsKey("logit_bias"),
                "logprobs / logit_bias 暂不支持跨协议转换");
        reject(openai.containsKey("modalities"), "多模态请求暂不支持跨协议转换");
        reject(openai.containsKey("parallel_tool_calls"), "parallel_tool_calls 暂不支持跨协议转换");
        Integer n = openai.getInteger("n");
        reject(n != null && n > 1, "n > 1（多候选）暂不支持跨协议转换");

        JSONObject anthropic = new JSONObject();
        anthropic.put("model", upstreamModel);

        JSONArray messages = new JSONArray();
        String system = null;
        JSONArray source = openai.getJSONArray("messages");
        if (source != null) {
            for (int i = 0; i < source.size(); i++) {
                JSONObject message = source.getJSONObject(i);
                String role = message.getString("role");
                if ("system".equals(role) || "developer".equals(role)) {
                    system = flattenContent(message.get("content"));
                    continue;
                }
                reject(!"user".equals(role) && !"assistant".equals(role),
                        "OpenAI messages 的 role 只能是 system/user/assistant，实际: " + role);
                JSONObject converted = new JSONObject();
                converted.put("role", role);
                converted.put("content", flattenContent(message.get("content")));
                messages.add(converted);
            }
        }
        anthropic.put("messages", messages);
        if (system != null) {
            anthropic.put("system", system);
        }

        Integer maxTokens = openai.getInteger("max_tokens");
        anthropic.put("max_tokens", maxTokens == null ? DEFAULT_MAX_TOKENS : maxTokens);
        copyIfPresent(openai, anthropic, "temperature");
        copyIfPresent(openai, anthropic, "top_p");
        JSONArray stop = openai.getJSONArray("stop");
        if (stop != null && !stop.isEmpty()) {
            anthropic.put("stop_sequences", stop);
        }
        if (openai.containsKey("stream")) {
            anthropic.put("stream", openai.getBooleanValue("stream"));
        }
        return anthropic;
    }

    // ------------------------------------------------------------------ 响应：openai -> anthropic（客户端是 anthropic）

    /**
     * OpenAI chat.completion 响应 → Anthropic message 响应。publicModel 是回给客户端的模型名。
     */
    public static JSONObject anthropicResponseFromOpenAi(JSONObject openai, String publicModel) {
        JSONObject choice = firstChoice(openai);
        JSONObject usage = openai.getJSONObject("usage");

        JSONObject anthropic = new JSONObject();
        anthropic.put("id", idOf(openai.getString("id"), "msg"));
        anthropic.put("type", "message");
        anthropic.put("role", "assistant");
        anthropic.put("model", publicModel);
        JSONArray content = new JSONArray();
        JSONObject text = new JSONObject();
        text.put("type", "text");
        text.put("text", choice == null || choice.getJSONObject("message") == null
                ? "" : choice.getJSONObject("message").getString("content"));
        content.add(text);
        anthropic.put("content", content);
        String finishReason = choice == null ? null : choice.getString("finish_reason");
        anthropic.put("stop_reason", stopReasonFromFinishReason(finishReason));
        anthropic.put("stop_sequence", null);
        JSONObject anthropicUsage = new JSONObject();
        anthropicUsage.put("input_tokens", usage == null ? 0 : usage.getIntValue("prompt_tokens"));
        anthropicUsage.put("output_tokens", usage == null ? 0 : usage.getIntValue("completion_tokens"));
        anthropic.put("usage", anthropicUsage);
        return anthropic;
    }

    // ------------------------------------------------------------------ 响应：anthropic -> openai（客户端是 openai）

    /**
     * Anthropic message 响应 → OpenAI chat.completion 响应。
     */
    public static JSONObject openAiResponseFromAnthropic(JSONObject anthropic, String publicModel) {
        StringBuilder text = new StringBuilder();
        JSONArray content = anthropic.getJSONArray("content");
        if (content != null) {
            for (int i = 0; i < content.size(); i++) {
                JSONObject block = content.getJSONObject(i);
                if ("text".equals(block.getString("type"))) {
                    text.append(block.getString("text"));
                } else {
                    // 透明路径不存在（客户端是 openai 时必然经过本转换），明确报错
                    throw new ConversionException("Anthropic 内容块类型 " + block.getString("type")
                            + " 无法映射到 OpenAI 协议（仅支持文本）");
                }
            }
        }
        JSONObject usage = anthropic.getJSONObject("usage");

        JSONObject message = new JSONObject();
        message.put("role", "assistant");
        message.put("content", text.toString());
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", finishReasonFromStopReason(anthropic.getString("stop_reason")));

        JSONObject openai = new JSONObject();
        openai.put("id", idOf(anthropic.getString("id"), "chatcmpl"));
        openai.put("object", "chat.completion");
        openai.put("created", System.currentTimeMillis() / 1000);
        openai.put("model", publicModel);
        JSONArray choices = new JSONArray();
        choices.add(choice);
        openai.put("choices", choices);
        JSONObject openaiUsage = new JSONObject();
        int input = usage == null ? 0 : usage.getIntValue("input_tokens");
        int output = usage == null ? 0 : usage.getIntValue("output_tokens");
        openaiUsage.put("prompt_tokens", input);
        openaiUsage.put("completion_tokens", output);
        openaiUsage.put("total_tokens", input + output);
        openai.put("usage", openaiUsage);
        return openai;
    }

    // ------------------------------------------------------------------ 非流式整体转换（转发层入口）

    /**
     * 跨协议的非流式响应整体转换。2xx → 语义转换（转不动抛 {@link ConversionException}，
     * 交由转发层切换候选）；非 2xx → 错误结构包装（openai 形态 {@code {"error":{...}}} ↔
     * anthropic 形态 {@code {"type":"error",...}}），尽力而为、永不抛——错误体原样给
     * 出去至少状态码是对的。body 不是合法 JSON 时原样返回（保留上游的原始字节）。
     *
     * @param publicModel 回给客户端的公开模型名（填进响应的 model 字段）
     */
    public static byte[] convertResponse(String publicModel, String upstreamProtocol, byte[] body, int status)
            throws ConversionException {
        if (body.length == 0) {
            return body;
        }
        JSONObject parsed;
        try {
            parsed = JSON.parseObject(new String(body, UTF8));
        } catch (RuntimeException e) {
            parsed = null;
        }
        if (parsed == null) {
            return body;
        }
        boolean anthropicUpstream = Protocol.isAnthropic(upstreamProtocol);
        if (status < 200 || status >= 300) {
            JSONObject converted = convertErrorShape(parsed, anthropicUpstream);
            return converted == null ? body : converted.toJSONString().getBytes(UTF8);
        }
        if (anthropicUpstream) {
            return openAiResponseFromAnthropic(parsed, publicModel).toJSONString().getBytes(UTF8);
        }
        return anthropicResponseFromOpenAi(parsed, publicModel).toJSONString().getBytes(UTF8);
    }

    /**
     * 错误结构包装：openai 形态 {"error":{...}} ↔ anthropic 形态 {"type":"error","error":{...}}。
     * 结构对不上返回 null（调用方回退为原样透传）。
     */
    private static JSONObject convertErrorShape(JSONObject upstreamBody, boolean anthropicUpstream) {
        try {
            if (anthropicUpstream) {
                // anthropic 上游错误 → openai 客户端
                JSONObject error = upstreamBody.getJSONObject("error");
                if (error == null || !upstreamBody.containsKey("error")) {
                    return null;
                }
                JSONObject converted = new JSONObject();
                converted.put("error", error);
                return converted;
            }
            // openai 上游错误 → anthropic 客户端
            JSONObject error = upstreamBody.getJSONObject("error");
            if (error == null) {
                return null;
            }
            JSONObject converted = new JSONObject();
            converted.put("type", "error");
            converted.put("error", error);
            return converted;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 映射表

    /**
     * finish_reason（OpenAI）→ stop_reason（Anthropic）。未知值按 end_turn 处理。
     */
    static String stopReasonFromFinishReason(String finishReason) {
        if (finishReason == null) {
            return null;
        }
        switch (finishReason) {
            case "stop":
            case "tool_calls":
            case "function_call":
                return "end_turn";
            case "length":
                return "max_tokens";
            case "content_filter":
                return "refusal";
            default:
                return "end_turn";
        }
    }

    /**
     * stop_reason（Anthropic）→ finish_reason（OpenAI）。未知值按 stop 处理。
     */
    static String finishReasonFromStopReason(String stopReason) {
        if (stopReason == null) {
            return null;
        }
        switch (stopReason) {
            case "max_tokens":
                return "length";
            case "refusal":
                return "content_filter";
            case "tool_use":
            case "end_turn":
            case "stop_sequence":
            default:
                return "stop";
        }
    }

    /**
     * 从 openai 响应里取第一个 choice（空响应返回 null——上游的错，不是转换的错）。
     */
    static JSONObject firstChoice(JSONObject openai) {
        JSONArray choices = openai.getJSONArray("choices");
        if (choices == null || choices.isEmpty()) {
            return null;
        }
        return choices.getJSONObject(0);
    }

    private static String idOf(String source, String prefix) {
        return source == null ? prefix + "-ferry" : source;
    }

    private static void copyIfPresent(JSONObject from, JSONObject to, String key) {
        if (from.containsKey(key)) {
            to.put(key, from.get(key));
        }
    }

    private static void reject(boolean condition, String message) {
        if (condition) {
            throw new ConversionException(message);
        }
    }
}

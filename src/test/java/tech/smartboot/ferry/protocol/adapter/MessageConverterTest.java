/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.protocol.adapter;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.Assert;
import org.junit.Test;

/**
 * Anthropic ↔ OpenAI 语义转换的口径单测：字段映射、usage 映射、finish_reason 映射、
 * 不可映射语义必须明确报错（ADR-010：不静默丢弃）。
 */
public class MessageConverterTest {

    // ------------------------------------------------------------------ 请求

    @Test
    public void anthropicRequestBecomesOpenAi() {
        JSONObject anthropic = JSON.parseObject("{"
                + "\"model\":\"claude-x\",\"max_tokens\":512,\"temperature\":0.3,\"top_p\":0.9,"
                + "\"system\":\"be brief\","
                + "\"stop_sequences\":[\"\\n\"],"
                + "\"messages\":["
                + "  {\"role\":\"user\",\"content\":\"hi\"},"
                + "  {\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"hello\"}]}"
                + "]}");
        JSONObject openai = MessageConverter.openAiRequestFromAnthropic(anthropic, "upstream-model");
        Assert.assertEquals("upstream-model", openai.getString("model"));
        Assert.assertEquals(512, openai.getIntValue("max_tokens"));
        Assert.assertEquals(0.3, openai.getDoubleValue("temperature"), 0.0001);
        Assert.assertEquals(0.9, openai.getDoubleValue("top_p"), 0.0001);
        JSONArray messages = openai.getJSONArray("messages");
        Assert.assertEquals("system 在最前", "system", messages.getJSONObject(0).getString("role"));
        Assert.assertEquals("be brief", messages.getJSONObject(0).getString("content"));
        Assert.assertEquals("user", messages.getJSONObject(1).getString("role"));
        Assert.assertEquals("hi", messages.getJSONObject(1).getString("content"));
        Assert.assertEquals("content blocks 数组要拍平", "hello", messages.getJSONObject(2).getString("content"));
        Assert.assertEquals("stop_sequences → stop", 1, openai.getJSONArray("stop").size());
    }

    @Test
    public void openAiRequestBecomesAnthropic() {
        JSONObject openai = JSON.parseObject("{"
                + "\"model\":\"gpt-x\",\"temperature\":0.2,\"top_p\":0.8,"
                + "\"messages\":["
                + "  {\"role\":\"system\",\"content\":\"be brief\"},"
                + "  {\"role\":\"user\",\"content\":\"hi\"}"
                + "],"
                + "\"max_tokens\":256,\"stop\":[\"\\n\"],\"stream\":true}");
        JSONObject anthropic = MessageConverter.anthropicRequestFromOpenAi(openai, "upstream-model");
        Assert.assertEquals("upstream-model", anthropic.getString("model"));
        Assert.assertEquals("system message → system 参数", "be brief", anthropic.getString("system"));
        Assert.assertEquals(256, anthropic.getIntValue("max_tokens"));
        Assert.assertEquals("stop → stop_sequences", 1, anthropic.getJSONArray("stop_sequences").size());
        Assert.assertTrue(anthropic.getBooleanValue("stream"));
        Assert.assertEquals(1, anthropic.getJSONArray("messages").size());
        Assert.assertEquals("user", anthropic.getJSONArray("messages").getJSONObject(0).getString("role"));
    }

    @Test
    public void openAiRequestWithoutMaxTokensGetsDefault() {
        JSONObject openai = JSON.parseObject("{\"model\":\"gpt-x\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        JSONObject anthropic = MessageConverter.anthropicRequestFromOpenAi(openai, "m");
        Assert.assertEquals("Anthropic 必填 max_tokens，缺省给默认值", MessageConverter.DEFAULT_MAX_TOKENS,
                anthropic.getIntValue("max_tokens"));
    }

    // ------------------------------------------------------------------ 不可映射语义必须报错

    @Test
    public void toolsAreRejectedInBothDirections() {
        try {
            MessageConverter.openAiRequestFromAnthropic(
                    JSON.parseObject("{\"model\":\"m\",\"tools\":[{\"name\":\"t\"}],\"messages\":[]}"), "m");
            Assert.fail("anthropic tools 应明确报错");
        } catch (ConversionException e) {
            Assert.assertTrue(e.getMessage().contains("tools"));
        }
        try {
            MessageConverter.anthropicRequestFromOpenAi(
                    JSON.parseObject("{\"model\":\"m\",\"tools\":[{\"type\":\"function\"}],\"messages\":[]}"), "m");
            Assert.fail("openai tools 应明确报错");
        } catch (ConversionException e) {
            Assert.assertTrue(e.getMessage().contains("tools"));
        }
    }

    @Test
    public void imageBlocksAreRejected() {
        JSONObject anthropic = JSON.parseObject("{\"model\":\"m\",\"messages\":[{\"role\":\"user\","
                + "\"content\":[{\"type\":\"image\",\"source\":{}}]}]}");
        try {
            MessageConverter.openAiRequestFromAnthropic(anthropic, "m");
            Assert.fail("图像块应明确报错");
        } catch (ConversionException e) {
            Assert.assertTrue(e.getMessage().contains("image") || e.getMessage().contains("内容块"));
        }
    }

    @Test
    public void structuredOutputIsRejected() {
        try {
            MessageConverter.anthropicRequestFromOpenAi(
                    JSON.parseObject("{\"model\":\"m\",\"response_format\":{\"type\":\"json_object\"},\"messages\":[]}"), "m");
            Assert.fail("response_format 应明确报错");
        } catch (ConversionException e) {
            Assert.assertTrue(e.getMessage().contains("response_format"));
        }
    }

    // ------------------------------------------------------------------ 响应

    @Test
    public void openAiResponseBecomesAnthropic() {
        JSONObject openai = JSON.parseObject("{"
                + "\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-x\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"answer\"},"
                + "\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":5,\"total_tokens\":8}}");
        JSONObject anthropic = MessageConverter.anthropicResponseFromOpenAi(openai, "public-model");
        Assert.assertEquals("message", anthropic.getString("type"));
        Assert.assertEquals("assistant", anthropic.getString("role"));
        Assert.assertEquals("public-model", anthropic.getString("model"));
        Assert.assertEquals("answer", anthropic.getJSONArray("content").getJSONObject(0).getString("text"));
        Assert.assertEquals("end_turn", anthropic.getString("stop_reason"));
        Assert.assertEquals(3, anthropic.getJSONObject("usage").getIntValue("input_tokens"));
        Assert.assertEquals(5, anthropic.getJSONObject("usage").getIntValue("output_tokens"));
    }

    @Test
    public void anthropicResponseBecomesOpenAi() {
        JSONObject anthropic = JSON.parseObject("{"
                + "\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-x\","
                + "\"content\":[{\"type\":\"text\",\"text\":\"answer\"}],"
                + "\"stop_reason\":\"max_tokens\","
                + "\"usage\":{\"input_tokens\":3,\"output_tokens\":5}}");
        JSONObject openai = MessageConverter.openAiResponseFromAnthropic(anthropic, "public-model");
        Assert.assertEquals("chat.completion", openai.getString("object"));
        Assert.assertEquals("public-model", openai.getString("model"));
        JSONObject choice = openai.getJSONArray("choices").getJSONObject(0);
        Assert.assertEquals("answer", choice.getJSONObject("message").getString("content"));
        Assert.assertEquals("length", choice.getString("finish_reason"));
        Assert.assertEquals(3, openai.getJSONObject("usage").getIntValue("prompt_tokens"));
        Assert.assertEquals(5, openai.getJSONObject("usage").getIntValue("completion_tokens"));
        Assert.assertEquals(8, openai.getJSONObject("usage").getIntValue("total_tokens"));
    }

    // ------------------------------------------------------------------ finish_reason 映射

    @Test
    public void finishReasonMappingsCoverBothDirections() {
        Assert.assertEquals("end_turn", MessageConverter.stopReasonFromFinishReason("stop"));
        Assert.assertEquals("max_tokens", MessageConverter.stopReasonFromFinishReason("length"));
        Assert.assertEquals("refusal", MessageConverter.stopReasonFromFinishReason("content_filter"));
        Assert.assertEquals("stop", MessageConverter.finishReasonFromStopReason("end_turn"));
        Assert.assertEquals("length", MessageConverter.finishReasonFromStopReason("max_tokens"));
        Assert.assertEquals("content_filter", MessageConverter.finishReasonFromStopReason("refusal"));
        Assert.assertNull("openai 无 finish_reason 时 anthropic 也不该有 stop_reason",
                MessageConverter.stopReasonFromFinishReason(null));
    }
}

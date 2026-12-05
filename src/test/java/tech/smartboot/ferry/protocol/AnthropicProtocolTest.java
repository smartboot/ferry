/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.protocol;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.Assert;
import org.junit.Test;
import tech.smartboot.ferry.MockUpstream;
import tech.smartboot.ferry.controller.GatewayTestHarness;
import tech.smartboot.ferry.core.config.ConfigLoader;
import tech.smartboot.ferry.core.config.FerryConfig;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.Charset;

/**
 * Anthropic 协议端到端：同协议透明代理、跨协议双向适配（JSON + 流式）、
 * 上游鉴权头、不可映射语义的明确报错、协议头透传。
 */
public class AnthropicProtocolTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    // ------------------------------------------------------------------ 同协议：透明代理

    @Test
    public void anthropicClientToAnthropicUpstreamIsTransparent() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.startAnthropic(upstreamPort, "anthropic-upstream");

            FerryConfig config = ConfigLoader.load(""
                    + "services:\n"
                    + "  - name: claude\n"
                    + "    protocol: anthropic\n"
                    + "    base-url: http://127.0.0.1:" + upstreamPort + "\n"
                    + "    api-key: sk-ant-upstream\n"
                    + "model-apis:\n"
                    + "  - name: ant\n"
                    + "    protocol: anthropic\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: claude-sonnet\n"
                    + "        providers:\n"
                    + "          - service: claude\n"
                    + "            model: claude-3-5-sonnet\n");
            harness = start(gatewayPort, config);

            HttpResult result = post(gatewayPort, "/v1/messages", "{"
                    + "\"model\":\"claude-sonnet\",\"max_tokens\":64,"
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            Assert.assertEquals(200, result.status);
            JSONObject body = JSON.parseObject(result.body);
            Assert.assertEquals("message", body.getString("type"));
            Assert.assertEquals("透明路径不改写响应体", "claude-3-5-sonnet", body.getString("model"));
            Assert.assertEquals(3, body.getJSONObject("usage").getIntValue("input_tokens"));

            // 上游鉴权头与端点
            Assert.assertEquals("anthropic 上游应打到 /v1/messages", "/v1/messages", upstream.lastPath());
            Assert.assertEquals("x-api-key=sk-ant-upstream", upstream.lastAnthropicHeaders().split(",")[0]);
            Assert.assertTrue("anthropic-version 头必须带", upstream.lastAnthropicHeaders().contains("2023-06-01"));
            Assert.assertEquals("openai 形态的 Authorization 不该发给 anthropic 上游", "", upstream.lastAuth());
            JSONObject upstreamRequest = JSON.parseObject(upstream.lastBody());
            Assert.assertEquals("请求体除 model 外原样透传", "claude-3-5-sonnet", upstreamRequest.getString("model"));
            Assert.assertEquals(64, upstreamRequest.getIntValue("max_tokens"));
        } finally {
            if (harness != null) {
                harness.shutdown();
            }
            if (upstream != null) {
                upstream.server().shutdown();
            }
        }
    }

    @Test
    public void anthropicSseIsRelayedWithCompletionDetection() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.startAnthropic(upstreamPort, "anthropic-upstream");

            FerryConfig config = ConfigLoader.load(""
                    + "services:\n"
                    + "  - name: claude\n"
                    + "    protocol: anthropic\n"
                    + "    base-url: http://127.0.0.1:" + upstreamPort + "\n"
                    + "model-apis:\n"
                    + "  - name: ant\n"
                    + "    protocol: anthropic\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: claude-sonnet\n"
                    + "        providers:\n"
                    + "          - service: claude\n");
            harness = start(gatewayPort, config);

            HttpResult result = post(gatewayPort, "/v1/messages", "{"
                    + "\"model\":\"claude-sonnet\",\"max_tokens\":64,\"stream\":true,"
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            Assert.assertEquals(200, result.status);
            Assert.assertTrue(result.contentType, result.contentType.startsWith("text/event-stream"));
            Assert.assertTrue("事件要原样透传", result.body.contains("event: message_start"));
            Assert.assertTrue(result.body.contains("event: content_block_delta"));
            Assert.assertTrue(result.body.contains("event: message_stop"));
        } finally {
            if (harness != null) {
                harness.shutdown();
            }
            if (upstream != null) {
                upstream.server().shutdown();
            }
        }
    }

    // ------------------------------------------------------------------ 跨协议：anthropic 客户端 → openai 上游

    @Test
    public void anthropicClientIsServedByOpenAiUpstream() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "openai-upstream", false);

            FerryConfig config = ConfigLoader.load(""
                    + "services:\n"
                    + "  - name: qwen\n"
                    + "    protocol: openai\n"
                    + "    base-url: http://127.0.0.1:" + upstreamPort + "/v1\n"
                    + "    api-key: sk-openai-upstream\n"
                    + "model-apis:\n"
                    + "  - name: ant\n"
                    + "    protocol: anthropic\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: claude-sonnet\n"
                    + "        providers:\n"
                    + "          - service: qwen\n"
                    + "            model: qwen-plus\n");
            harness = start(gatewayPort, config);

            HttpResult result = post(gatewayPort, "/v1/messages", "{"
                    + "\"model\":\"claude-sonnet\",\"max_tokens\":64,\"system\":\"be brief\","
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            Assert.assertEquals(200, result.status);
            JSONObject body = JSON.parseObject(result.body);
            Assert.assertEquals("anthropic 客户端要收到 anthropic message", "message", body.getString("type"));
            Assert.assertEquals("公开模型名回给客户端", "claude-sonnet", body.getString("model"));
            Assert.assertEquals("ok", body.getJSONArray("content").getJSONObject(0).getString("text"));
            Assert.assertEquals("end_turn", body.getString("stop_reason"));
            Assert.assertEquals(3, body.getJSONObject("usage").getIntValue("input_tokens"));
            Assert.assertEquals(5, body.getJSONObject("usage").getIntValue("output_tokens"));

            // 上游收到的是 openai 请求
            Assert.assertEquals("/v1/chat/completions", upstream.lastPath());
            Assert.assertEquals("Bearer sk-openai-upstream", upstream.lastAuth());
            JSONObject upstreamRequest = JSON.parseObject(upstream.lastBody());
            Assert.assertEquals("qwen-plus", upstreamRequest.getString("model"));
            Assert.assertEquals("system 参数要变成 system message",
                    "be brief", upstreamRequest.getJSONArray("messages").getJSONObject(0).getString("content"));
            Assert.assertEquals(64, upstreamRequest.getIntValue("max_tokens"));
        } finally {
            if (harness != null) {
                harness.shutdown();
            }
            if (upstream != null) {
                upstream.server().shutdown();
            }
        }
    }

    @Test
    public void anthropicStreamClientIsServedByOpenAiUpstream() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "openai-upstream", false);

            FerryConfig config = ConfigLoader.load(""
                    + "services:\n"
                    + "  - name: qwen\n"
                    + "    protocol: openai\n"
                    + "    base-url: http://127.0.0.1:" + upstreamPort + "/v1\n"
                    + "model-apis:\n"
                    + "  - name: ant\n"
                    + "    protocol: anthropic\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: claude-sonnet\n"
                    + "        providers:\n"
                    + "          - service: qwen\n");
            harness = start(gatewayPort, config);

            HttpResult result = post(gatewayPort, "/v1/messages", "{"
                    + "\"model\":\"claude-sonnet\",\"max_tokens\":64,\"stream\":true,"
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            Assert.assertEquals(200, result.status);
            Assert.assertTrue(result.contentType, result.contentType.startsWith("text/event-stream"));
            Assert.assertTrue("openai chunk 要翻译成 anthropic 事件",
                    result.body.contains("event: message_start"));
            Assert.assertTrue(result.body.contains("event: content_block_delta"));
            Assert.assertTrue(result.body.contains("\"text\":\"part0\""));
            Assert.assertTrue("usage 要映射", result.body.contains("\"input_tokens\":3")
                    || result.body.contains("\"input_tokens\":0"));
            Assert.assertTrue("收尾要有序列完整性", result.body.contains("event: message_stop"));
            Assert.assertFalse("不能漏出 openai 的 [DONE]", result.body.contains("[DONE]"));
        } finally {
            if (harness != null) {
                harness.shutdown();
            }
            if (upstream != null) {
                upstream.server().shutdown();
            }
        }
    }

    // ------------------------------------------------------------------ 跨协议：openai 客户端 → anthropic 上游

    @Test
    public void openAiClientIsServedByAnthropicUpstream() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.startAnthropic(upstreamPort, "anthropic-upstream");

            FerryConfig config = ConfigLoader.load(""
                    + "services:\n"
                    + "  - name: claude\n"
                    + "    protocol: anthropic\n"
                    + "    base-url: http://127.0.0.1:" + upstreamPort + "\n"
                    + "model-apis:\n"
                    + "  - name: chat\n"
                    + "    protocol: openai\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: gpt-4o\n"
                    + "        providers:\n"
                    + "          - service: claude\n"
                    + "            model: claude-3-5-sonnet\n");
            harness = start(gatewayPort, config);

            HttpResult result = post(gatewayPort, "/v1/chat/completions", "{"
                    + "\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"system\",\"content\":\"be brief\"},"
                    + "{\"role\":\"user\",\"content\":\"hi\"}]}");
            Assert.assertEquals(200, result.status);
            JSONObject body = JSON.parseObject(result.body);
            Assert.assertEquals("chat.completion", body.getString("object"));
            Assert.assertEquals("公开模型名回给客户端", "gpt-4o", body.getString("model"));
            JSONObject choice = body.getJSONArray("choices").getJSONObject(0);
            Assert.assertEquals("ok", choice.getJSONObject("message").getString("content"));
            Assert.assertEquals("stop", choice.getString("finish_reason"));
            Assert.assertEquals(3, body.getJSONObject("usage").getIntValue("prompt_tokens"));
            Assert.assertEquals(5, body.getJSONObject("usage").getIntValue("completion_tokens"));

            // 上游收到的是 anthropic 请求
            Assert.assertEquals("/v1/messages", upstream.lastPath());
            JSONObject upstreamRequest = JSON.parseObject(upstream.lastBody());
            Assert.assertEquals("claude-3-5-sonnet", upstreamRequest.getString("model"));
            Assert.assertEquals("system message 要变成 system 参数",
                    "be brief", upstreamRequest.getString("system"));
            Assert.assertEquals("max_tokens 缺省要给默认值",
                    tech.smartboot.ferry.protocol.adapter.MessageConverter.DEFAULT_MAX_TOKENS,
                    upstreamRequest.getIntValue("max_tokens"));
        } finally {
            if (harness != null) {
                harness.shutdown();
            }
            if (upstream != null) {
                upstream.server().shutdown();
            }
        }
    }

    @Test
    public void openAiStreamClientIsServedByAnthropicUpstream() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.startAnthropic(upstreamPort, "anthropic-upstream");

            FerryConfig config = ConfigLoader.load(""
                    + "services:\n"
                    + "  - name: claude\n"
                    + "    protocol: anthropic\n"
                    + "    base-url: http://127.0.0.1:" + upstreamPort + "\n"
                    + "model-apis:\n"
                    + "  - name: chat\n"
                    + "    protocol: openai\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: gpt-4o\n"
                    + "        providers:\n"
                    + "          - service: claude\n");
            harness = start(gatewayPort, config);

            HttpResult result = post(gatewayPort, "/v1/chat/completions", "{"
                    + "\"model\":\"gpt-4o\",\"stream\":true,"
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            Assert.assertEquals(200, result.status);
            Assert.assertTrue("anthropic 事件要翻译成 openai chunk",
                    result.body.contains("\"object\":\"chat.completion.chunk\""));
            Assert.assertTrue(result.body.contains("\"content\":\"part0\""));
            Assert.assertTrue("finish_reason 要在最终 chunk",
                    result.body.contains("\"finish_reason\":\"stop\""));
            Assert.assertTrue("usage 帧要按 openai 语义补", result.body.contains("\"choices\":[]"));
            Assert.assertTrue("收尾要补 [DONE]", result.body.contains("data: [DONE]"));
        } finally {
            if (harness != null) {
                harness.shutdown();
            }
            if (upstream != null) {
                upstream.server().shutdown();
            }
        }
    }

    // ------------------------------------------------------------------ 不可映射语义与混合池

    @Test
    public void toolsAreRejectedWhenOnlyConvertibleCandidatesExist() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "openai-upstream", false);

            FerryConfig config = ConfigLoader.load(""
                    + "services:\n"
                    + "  - name: qwen\n"
                    + "    protocol: openai\n"
                    + "    base-url: http://127.0.0.1:" + upstreamPort + "/v1\n"
                    + "model-apis:\n"
                    + "  - name: ant\n"
                    + "    protocol: anthropic\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: claude-sonnet\n"
                    + "        providers:\n"
                    + "          - service: qwen\n");
            harness = start(gatewayPort, config);

            HttpResult result = post(gatewayPort, "/v1/messages", "{"
                    + "\"model\":\"claude-sonnet\",\"max_tokens\":64,"
                    + "\"tools\":[{\"name\":\"search\",\"description\":\"d\",\"input_schema\":{\"type\":\"object\"}}],"
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            Assert.assertEquals("不可转换的请求要明确 400，不是静默丢弃或 502",
                    400, result.status);
            Assert.assertTrue("错误要说清原因", result.body.contains("tools"));
        } finally {
            if (harness != null) {
                harness.shutdown();
            }
            if (upstream != null) {
                upstream.server().shutdown();
            }
        }
    }

    @Test
    public void mixedPoolPrefersSameProtocolCandidateForTools() throws Exception {
        int openaiPort = freePort();
        int anthropicPort = freePort();
        int gatewayPort = freePort();

        MockUpstream openaiUpstream = null;
        MockUpstream anthropicUpstream = null;
        GatewayTestHarness harness = null;
        try {
            openaiUpstream = MockUpstream.start(openaiPort, "openai-upstream", false);
            anthropicUpstream = MockUpstream.startAnthropic(anthropicPort, "anthropic-upstream");

            // 混合池：openai 服务不可转换 tools（跳过），anthropic 服务同协议透传（成功）
            FerryConfig config = ConfigLoader.load(""
                    + "services:\n"
                    + "  - name: qwen\n"
                    + "    protocol: openai\n"
                    + "    base-url: http://127.0.0.1:" + openaiPort + "/v1\n"
                    + "  - name: claude\n"
                    + "    protocol: anthropic\n"
                    + "    base-url: http://127.0.0.1:" + anthropicPort + "\n"
                    + "model-apis:\n"
                    + "  - name: ant\n"
                    + "    protocol: anthropic\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: claude-sonnet\n"
                    + "        providers:\n"
                    + "          - service: qwen\n"
                    + "            weight: 100\n"
                    + "          - service: claude\n"
                    + "            weight: 1\n");
            harness = start(gatewayPort, config);

            HttpResult result = post(gatewayPort, "/v1/messages", "{"
                    + "\"model\":\"claude-sonnet\",\"max_tokens\":64,"
                    + "\"tools\":[{\"name\":\"search\",\"description\":\"d\",\"input_schema\":{\"type\":\"object\"}}],"
                    + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            Assert.assertEquals("可转换的候选被跳过时，同协议候选要接住", 200, result.status);
            Assert.assertEquals("tools 原样到了 anthropic 上游",
                    "/v1/messages", anthropicUpstream.lastPath());
            Assert.assertTrue(JSON.parseObject(anthropicUpstream.lastBody()).containsKey("tools"));
        } finally {
            if (harness != null) {
                harness.shutdown();
            }
            if (openaiUpstream != null) {
                openaiUpstream.server().shutdown();
            }
            if (anthropicUpstream != null) {
                anthropicUpstream.server().shutdown();
            }
        }
    }

    @Test
    public void anthropicModelsListUsesAnthropicShape() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.startAnthropic(upstreamPort, "anthropic-upstream");

            FerryConfig config = ConfigLoader.load(""
                    + "services:\n"
                    + "  - name: claude\n"
                    + "    protocol: anthropic\n"
                    + "    base-url: http://127.0.0.1:" + upstreamPort + "\n"
                    + "model-apis:\n"
                    + "  - name: ant\n"
                    + "    protocol: anthropic\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: claude-sonnet\n"
                    + "        providers:\n"
                    + "          - service: claude\n");
            harness = start(gatewayPort, config);

            HttpResult result = get(gatewayPort, "/v1/models");
            Assert.assertEquals(200, result.status);
            JSONObject body = JSON.parseObject(result.body);
            Assert.assertEquals("anthropic 形状：data[].type = model",
                    "model", body.getJSONArray("data").getJSONObject(0).getString("type"));
            Assert.assertEquals("claude-sonnet", body.getJSONArray("data").getJSONObject(0).getString("id"));
            Assert.assertFalse(body.containsKey("object"));
        } finally {
            if (harness != null) {
                harness.shutdown();
            }
            if (upstream != null) {
                upstream.server().shutdown();
            }
        }
    }

    // ------------------------------------------------------------------ 组装

    private static GatewayTestHarness start(int gatewayPort, FerryConfig config) {
        return GatewayTestHarness.start(config, gatewayPort);
    }

    private static int freePort() throws IOException {
        ServerSocket socket = new ServerSocket(0);
        try {
            return socket.getLocalPort();
        } finally {
            socket.close();
        }
    }

    private static HttpResult post(int port, String path, String payload) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Authorization", "Bearer test-client");
        connection.setRequestProperty("anthropic-version", "2023-06-01");
        OutputStream out = connection.getOutputStream();
        out.write(payload.getBytes(UTF8));
        out.close();
        return execute(connection);
    }

    private static HttpResult get(int port, String path) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Authorization", "Bearer test-client");
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(15000);
        return execute(connection);
    }

    private static HttpResult execute(HttpURLConnection connection) throws Exception {
        int status = connection.getResponseCode();
        InputStream input = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        if (input != null) {
            byte[] buffer = new byte[1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
            input.close();
        }
        HttpResult result = new HttpResult(status, connection.getHeaderField("Content-Type"),
                new String(output.toByteArray(), UTF8));
        connection.disconnect();
        return result;
    }

    private static final class HttpResult {
        private final int status;
        private final String contentType;
        private final String body;

        private HttpResult(int status, String contentType, String body) {
            this.status = status;
            this.contentType = contentType == null ? "" : contentType;
            this.body = body;
        }
    }
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.Assert;
import org.junit.Test;
import tech.smartboot.ferry.MockUpstream;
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
 * /admin 管理面：fail-closed（未配 key = 404）、鉴权、用量/指标/状态/配置四个视图，
 * 以及数据面请求之后的 token 归集（JSON usage 与 SSE usage 帧）。
 */
public class AdminEndpointsTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    @Test
    public void adminEndpointsAreClosedWhenNoKeyConfigured() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "only", false);
            harness = start(gatewayPort, upstreamPort, false, "sk-admin-0001");

            // 未配 admin.api-keys：所有 /admin 路径 404，不暴露管理面存在性
            // （即使请求方恰好带了将来才配置的 key）
            HttpResult noKey = get(gatewayPort, "/admin/usage", null);
            Assert.assertEquals(404, noKey.status);
            Assert.assertEquals(404, get(gatewayPort, "/admin/metrics", "sk-admin-0001").status);
            Assert.assertEquals(404, get(gatewayPort, "/admin/status", "wrong").status);
            Assert.assertEquals(404, get(gatewayPort, "/admin/config", null).status);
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
    public void adminEndpointsRequireConfiguredKey() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "only", false);
            harness = start(gatewayPort, upstreamPort, true, "sk-admin-0001");

            Assert.assertEquals("错 key 视同 404", 404, get(gatewayPort, "/admin/usage", "sk-wrong").status);
            Assert.assertEquals("无 key 视同 404", 404, get(gatewayPort, "/admin/usage", null).status);
            Assert.assertEquals(200, get(gatewayPort, "/admin/usage", "sk-admin-0001").status);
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
    public void usageRecordsTokensFromJsonResponse() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "only", false);
            harness = start(gatewayPort, upstreamPort, true, "sk-admin-0001");

            HttpResult chat = post(gatewayPort, "/v1/chat/completions",
                    "{\"model\":\"public-model\",\"stream\":false}");
            Assert.assertEquals(200, chat.status);

            HttpResult usage = get(gatewayPort, "/admin/usage", "sk-admin-0001");
            Assert.assertEquals(200, usage.status);
            JSONObject usageJson = JSON.parseObject(usage.body);
            Assert.assertEquals(0, usageJson.getIntValue("inFlight"));
            JSONObject route = usageJson.getJSONArray("routes").getJSONObject(0);
            Assert.assertEquals("chat", route.getString("api"));
            Assert.assertEquals("public-model", route.getString("model"));
            Assert.assertEquals("only", route.getString("service"));
            Assert.assertEquals(1L, route.getLongValue("requests"));
            Assert.assertEquals(1L, route.getLongValue("success"));
            Assert.assertEquals("JSON usage 应被归集", 1L, route.getLongValue("withUsage"));
            Assert.assertEquals(3L, route.getLongValue("promptTokens"));
            Assert.assertEquals(5L, route.getLongValue("completionTokens"));
            Assert.assertTrue("时长应被记录", route.containsKey("avgDurationMs"));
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
    public void usageRecordsTokensFromSseUsageFrame() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "only", false);
            harness = start(gatewayPort, upstreamPort, true, "sk-admin-0001");

            HttpResult chat = post(gatewayPort, "/v1/chat/completions",
                    "{\"model\":\"public-model\",\"stream\":true}");
            Assert.assertEquals(200, chat.status);
            Assert.assertTrue(chat.body.contains("data: [DONE]"));

            HttpResult usage = get(gatewayPort, "/admin/usage", "sk-admin-0001");
            JSONObject route = JSON.parseObject(usage.body).getJSONArray("routes").getJSONObject(0);
            Assert.assertEquals("SSE usage 帧应被归集", 1L, route.getLongValue("withUsage"));
            Assert.assertEquals(3L, route.getLongValue("promptTokens"));
            Assert.assertEquals(5L, route.getLongValue("completionTokens"));
            Assert.assertNotNull("首字延迟应有值", route.get("avgFirstByteMs"));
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
    public void metricsStatusAndConfigViews() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "only", false);
            harness = start(gatewayPort, upstreamPort, true, "sk-admin-0001");

            Assert.assertEquals(200, post(gatewayPort, "/v1/chat/completions",
                    "{\"model\":\"public-model\"}").status);

            HttpResult metrics = get(gatewayPort, "/admin/metrics", "sk-admin-0001");
            Assert.assertEquals(200, metrics.status);
            Assert.assertTrue(metrics.contentType.startsWith("text/plain"));
            Assert.assertTrue(metrics.body.contains("ferry_requests_total{"));
            Assert.assertTrue(metrics.body.contains("ferry_tokens_prompt_total{"));

            HttpResult status = get(gatewayPort, "/admin/status", "sk-admin-0001");
            JSONObject statusJson = JSON.parseObject(status.body);
            Assert.assertTrue(statusJson.getBooleanValue("ready"));
            Assert.assertEquals(0, statusJson.getIntValue("inFlight"));
            Assert.assertEquals(1, statusJson.getIntValue("services"));
            Assert.assertTrue("uptime 应非负", statusJson.getIntValue("uptimeSeconds") >= 0);

            HttpResult configView = get(gatewayPort, "/admin/config", "sk-admin-0001");
            JSONObject configJson = JSON.parseObject(configView.body);
            Assert.assertEquals("http://127.0.0.1:" + upstreamPort + "/v1",
                    configJson.getJSONArray("services").getJSONObject(0).getString("baseUrl"));
            Assert.assertEquals("上游 api-key 必须掩码",
                    "upst****", configJson.getJSONArray("services").getJSONObject(0).getString("apiKey"));
            Assert.assertFalse("配置视图不能出现密钥原文", configView.body.contains("upstream-secret-key"));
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

    /**
     * 完整数据面 + 管理面的网关。enableAdmin=false 时不配 admin.api-keys。
     */
    private static GatewayTestHarness start(int gatewayPort, int upstreamPort, boolean enableAdmin, String adminKey)
            throws IOException {
        String adminSection = enableAdmin ? ""
                + "admin:\n"
                + "  api-keys:\n"
                + "    - " + adminKey + "\n" : "";
        FerryConfig config = ConfigLoader.load(""
                + "services:\n"
                + "  - name: only\n"
                + "    base-url: http://127.0.0.1:" + upstreamPort + "/v1\n"
                + "    api-key: upstream-secret-key\n"
                + "model-apis:\n"
                + "  - name: chat\n"
                + "    api-keys:\n"
                + "      - test-client\n"
                + "    models:\n"
                + "      - name: public-model\n"
                + "        providers:\n"
                + "          - service: only\n"
                + adminSection);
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

    private static HttpResult get(int port, String path, String adminKey) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod("GET");
        if (adminKey != null) {
            connection.setRequestProperty("Authorization", "Bearer " + adminKey);
        }
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(15000);
        return execute(connection);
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
        OutputStream out = connection.getOutputStream();
        out.write(payload.getBytes(UTF8));
        out.close();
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

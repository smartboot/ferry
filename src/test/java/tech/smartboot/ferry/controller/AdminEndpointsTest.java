/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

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
 * 管理面视图与 token 归集（数据面路径）：
 * <ul>
 *   <li>token 归集（JSON usage / SSE usage 帧 / 首字延迟）走真实网关请求，读指标对象断言；</li>
 *   <li>status/config 视图直接调 Controller 方法（普通值返回方法，Context 参数仅给
 *       鉴权拦截器用，传 null 即可）——HTTP 层（鉴权拦截器、序列化）由
 *       {@code ContainerBootstrapTest} 在真实容器里覆盖。</li>
 * </ul>
 */
public class AdminEndpointsTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    @Test
    public void usageRecordsTokensFromJsonResponse() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "only", false);
            harness = start(gatewayPort, upstreamPort);

            HttpResult chat = post(gatewayPort, "/v1/chat/completions",
                    "{\"model\":\"public-model\",\"stream\":false}");
            Assert.assertEquals(200, chat.status);

            JSONObject route = routeRow(harness);
            Assert.assertEquals("chat", route.getString("api"));
            Assert.assertEquals("public-model", route.getString("model"));
            Assert.assertEquals("only", route.getString("service"));
            Assert.assertEquals(1L, route.getLongValue("requests"));
            Assert.assertEquals(1L, route.getLongValue("success"));
            Assert.assertEquals("JSON usage 应被归集", 1L, route.getLongValue("withUsage"));
            Assert.assertEquals(3L, route.getLongValue("promptTokens"));
            Assert.assertEquals(5L, route.getLongValue("completionTokens"));
            Assert.assertTrue("时长应被记录", route.containsKey("avgDurationMs"));
            Assert.assertEquals(0L, harness.metrics.totalInflight());
        } finally {
            shutdown(harness, upstream);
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
            harness = start(gatewayPort, upstreamPort);

            HttpResult chat = post(gatewayPort, "/v1/chat/completions",
                    "{\"model\":\"public-model\",\"stream\":true}");
            Assert.assertEquals(200, chat.status);
            Assert.assertTrue(chat.body.contains("data: [DONE]"));

            JSONObject route = routeRow(harness);
            Assert.assertEquals("SSE usage 帧应被归集", 1L, route.getLongValue("withUsage"));
            Assert.assertEquals(3L, route.getLongValue("promptTokens"));
            Assert.assertEquals(5L, route.getLongValue("completionTokens"));
            Assert.assertNotNull("首字延迟应有值", route.get("avgFirstByteMs"));
        } finally {
            shutdown(harness, upstream);
        }
    }

    @Test
    public void statusAndViewMethodContent() throws Exception {
        int upstreamPort = freePort();
        FerryConfig config = config(upstreamPort);
        tech.smartboot.ferry.provider.ProviderRegistry registry = new tech.smartboot.ferry.provider.ProviderRegistry();
        registry.setConfig(config);
        registry.init();
        try {
            tech.smartboot.ferry.controller.admin.AdminController admin =
                    new tech.smartboot.ferry.controller.admin.AdminController();
            admin.setUsageMetrics(new tech.smartboot.ferry.metrics.UsageMetrics());
            admin.setProviderRegistry(registry);
            admin.setRouterTable(null);

            JSONObject status = admin.status(null);
            Assert.assertTrue(status.getBooleanValue("ready"));
            Assert.assertEquals(1, status.getIntValue("services"));
            Assert.assertEquals(1, status.getIntValue("modelApis"));
            Assert.assertTrue("uptime 应非负", status.getIntValue("uptimeSeconds") >= 0);

            JSONObject configView = admin.configView(null);
            Assert.assertEquals("upst****",
                    configView.getJSONArray("services").getJSONObject(0).getString("apiKey"));
            Assert.assertEquals("http://127.0.0.1:" + upstreamPort + "/v1",
                    configView.getJSONArray("services").getJSONObject(0).getString("baseUrl"));
            Assert.assertEquals("chat", configView.getJSONArray("modelApis").getJSONObject(0).getString("name"));
        } finally {
            registry.close();
        }
    }

    // ------------------------------------------------------------------ 组装

    private static JSONObject routeRow(GatewayTestHarness harness) {
        return harness.metrics.usageData().getJSONArray("routes").getJSONObject(0);
    }

    private static FerryConfig config(int upstreamPort) {
        return ConfigLoader.load(""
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
                + "          - service: only\n");
    }

    private static GatewayTestHarness start(int gatewayPort, int upstreamPort) throws IOException {
        return GatewayTestHarness.start(config(upstreamPort), gatewayPort);
    }

    private static void shutdown(GatewayTestHarness harness, MockUpstream upstream) {
        if (harness != null) {
            harness.shutdown();
        }
        if (upstream != null) {
            upstream.server().shutdown();
        }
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

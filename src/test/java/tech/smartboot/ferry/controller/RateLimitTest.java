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
import java.util.concurrent.atomic.AtomicReference;

/**
 * 入口级限流与并发上限：429 + Retry-After、拒绝计数、并发租约随终态释放。
 */
public class RateLimitTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /**
     * rate-limit: 2（桶容量 2）：头两个请求放行，第三个 429 并带 Retry-After。
     * 测试执行远快于补水周期（500ms/token），不会因时间流逝误放行。
     */
    @Test
    public void rateLimitReturns429WithRetryAfter() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "only", false);
            harness = start(gatewayPort, upstreamPort, 2, 0);

            Assert.assertEquals(200, post(gatewayPort).status);
            Assert.assertEquals(200, post(gatewayPort).status);
            HttpResult rejected = post(gatewayPort);
            Assert.assertEquals(429, rejected.status);
            Assert.assertNotNull("429 必须带 Retry-After", rejected.retryAfter);
            Assert.assertTrue(Integer.parseInt(rejected.retryAfter) >= 1);
            Assert.assertTrue(rejected.body.contains("rate_limit_error"));

            // 拒绝要被记入消费者维度（审计看得见）
            HttpResult usage = get(gatewayPort, "/admin/usage");
            JSONObject key = JSON.parseObject(usage.body).getJSONArray("keys").getJSONObject(0);
            Assert.assertEquals(1L, key.getLongValue("rejected"));
            Assert.assertEquals("被限流的请求不该占终态计数", 2L, key.getLongValue("requests"));
        } finally {
            if (harness != null) {
                harness.shutdown();
            }
            if (upstream != null) {
                upstream.server().shutdown();
            }
        }
    }

    /**
     * max-concurrency: 1：一个长流式请求占满在途名额时，第二个请求 429；
     * 第一个断开后名额释放，第三个请求恢复 200。
     */
    @Test
    public void concurrencyLimitFreesAfterClientDisconnect() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        final AtomicReference<HttpURLConnection> streaming = new AtomicReference<HttpURLConnection>();
        try {
            upstream = MockUpstream.start(upstreamPort, "only", false);
            harness = start(gatewayPort, upstreamPort, 0, 1);

            // 后台线程持有一个慢流式请求（simulate_disconnect 让上游持续写）
            Thread holder = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        streaming.set(postStreaming(gatewayPort));
                    } catch (Exception ignored) {
                        // 主线程会主动断开它
                    }
                }
            });
            holder.start();

            Assert.assertTrue("上游应收到流式请求",
                    upstream.awaitStreamingRequest(10, java.util.concurrent.TimeUnit.SECONDS));

            HttpResult rejected = post(gatewayPort);
            Assert.assertEquals("在途名额被占时应拒绝", 429, rejected.status);
            Assert.assertTrue(rejected.body.contains("concurrency_limited"));

            // 断开持占请求 → onConnectionClosed 释放租约
            HttpURLConnection connection = streaming.get();
            if (connection != null) {
                connection.disconnect();
            }
            long deadline = System.currentTimeMillis() + 5000;
            int status = 0;
            while (System.currentTimeMillis() < deadline) {
                HttpResult retry = post(gatewayPort);
                status = retry.status;
                if (status == 200) {
                    break;
                }
                Thread.sleep(50);
            }
            Assert.assertEquals("断开后名额应释放，请求恢复 200", 200, status);
            holder.join(1000);
        } finally {
            HttpURLConnection connection = streaming.get();
            if (connection != null) {
                connection.disconnect();
            }
            if (harness != null) {
                harness.shutdown();
            }
            if (upstream != null) {
                upstream.server().shutdown();
            }
        }
    }

    /**
     * 未知模型名的请求不消耗限流额度（模型解析在准入之前）。
     */
    @Test
    public void unknownModelDoesNotConsumeRateBudget() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        GatewayTestHarness harness = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "only", false);
            harness = start(gatewayPort, upstreamPort, 1, 0);

            HttpResult miss = post(gatewayPort, "{\"model\":\"no-such-model\"}");
            Assert.assertEquals(404, miss.status);
            // rate-limit=1 的额度还在：真实请求应放行
            Assert.assertEquals(200, post(gatewayPort).status);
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

    private static GatewayTestHarness start(int gatewayPort, int upstreamPort, int rateLimit, int maxConcurrency)
            throws IOException {
        FerryConfig config = ConfigLoader.load(""
                + "services:\n"
                + "  - name: only\n"
                + "    base-url: http://127.0.0.1:" + upstreamPort + "/v1\n"
                + "model-apis:\n"
                + "  - name: chat\n"
                + "    api-keys:\n"
                + "      - test-client\n"
                + "    rate-limit: " + rateLimit + "\n"
                + (maxConcurrency > 0 ? "    max-concurrency: " + maxConcurrency + "\n" : "")
                + "    models:\n"
                + "      - name: public-model\n"
                + "        providers:\n"
                + "          - service: only\n"
                + "admin:\n"
                + "  api-keys:\n"
                + "    - sk-admin-0001\n");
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

    private static HttpResult post(int port) throws Exception {
        return post(port, "{\"model\":\"public-model\"}");
    }

    private static HttpResult post(int port, String payload) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + "/v1/chat/completions").openConnection();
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

    /**
     * 慢流式请求（simulate_disconnect 让上游持续写），持有连接不断开。
     */
    private static HttpURLConnection postStreaming(int port) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + "/v1/chat/completions").openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(30000);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Authorization", "Bearer test-client");
        OutputStream out = connection.getOutputStream();
        out.write("{\"model\":\"public-model\",\"stream\":true,\"simulate_disconnect\":true}".getBytes(UTF8));
        out.close();
        InputStream input = connection.getInputStream();
        byte[] buffer = new byte[256];
        if (input.read(buffer) >= 0) {
            // 读到首块即可返回，连接保持打开由主线程支配
        }
        return connection;
    }

    private static HttpResult get(int port, String path) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Authorization", "Bearer sk-admin-0001");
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
        HttpResult result = new HttpResult(status, connection.getHeaderField("Retry-After"),
                new String(output.toByteArray(), UTF8));
        connection.disconnect();
        return result;
    }

    private static final class HttpResult {
        private final int status;
        private final String retryAfter;
        private final String body;

        private HttpResult(int status, String retryAfter, String body) {
            this.status = status;
            this.retryAfter = retryAfter;
            this.body = body;
        }
    }
}

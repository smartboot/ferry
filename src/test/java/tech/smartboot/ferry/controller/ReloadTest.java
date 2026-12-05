/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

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
 * 热更新的数据面换代机制：<b>先换连接池、再换路由表</b>（与 AdminController.reload 的
 * 编排同序——那份编排的 HTTP 层由 ContainerBootstrapTest 在真实容器里覆盖）。
 * 验证：新路由立即生效、新增模型可用、在途流式请求持旧连接继续收尾（换代不切断）。
 */
public class ReloadTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    @Test
    public void hotSwapReplacesRoutesAndKeepsInflightStreams() throws Exception {
        int upstreamAPort = freePort();
        int upstreamBPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstreamA = null;
        MockUpstream upstreamB = null;
        GatewayTestHarness harness = null;
        final AtomicReference<HttpURLConnection> streaming = new AtomicReference<HttpURLConnection>();
        try {
            upstreamA = MockUpstream.start(upstreamAPort, "old-upstream", false);
            upstreamB = MockUpstream.start(upstreamBPort, "new-upstream", false);
            harness = GatewayTestHarness.start(config(upstreamAPort, false), gatewayPort);

            // v1：public-model -> old-upstream
            HttpResult before = post(gatewayPort, "{\"model\":\"public-model\"}");
            Assert.assertEquals(200, before.status);
            Assert.assertEquals("old-upstream", before.provider);

            // 占住一个慢流式请求（在旧代连接上，upgrade 后持引用收尾）
            Thread holder = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        streaming.set(openStreaming(gatewayPort));
                    } catch (Exception ignored) {
                        // 主线程负责断开
                    }
                }
            });
            holder.start();
            Assert.assertTrue("上游应收到流式请求",
                    upstreamA.awaitStreamingRequest(10, java.util.concurrent.TimeUnit.SECONDS));

            // 热更新编排（与 AdminController.reload 同序）：先连接池，后路由表
            FerryConfig fresh = config(upstreamBPort, true);
            harness.registry.reload(fresh);
            harness.routerTable.applyConfig(fresh);

            // 新路由立即生效
            HttpResult after = post(gatewayPort, "{\"model\":\"public-model\"}");
            Assert.assertEquals(200, after.status);
            Assert.assertEquals("reload 后应走新上游", "new-upstream", after.provider);

            // reload 新增的模型可用
            HttpResult added = post(gatewayPort, "{\"model\":\"extra-model\"}");
            Assert.assertEquals("reload 新增的模型应可用", 200, added.status);
            Assert.assertEquals("new-upstream", added.provider);

            // 在途流继续送达：换代没有切断旧连接
            HttpURLConnection connection = streaming.get();
            Assert.assertNotNull("流式连接应已建立", connection);
            InputStream input = connection.getInputStream();
            byte[] buffer = new byte[512];
            int read = input.read(buffer);
            Assert.assertTrue("reload 后在途流应继续有数据", read > 0);
            connection.disconnect();
            holder.join(1000);
        } finally {
            HttpURLConnection connection = streaming.get();
            if (connection != null) {
                connection.disconnect();
            }
            if (harness != null) {
                harness.shutdown();
            }
            if (upstreamA != null) {
                upstreamA.server().shutdown();
            }
            if (upstreamB != null) {
                upstreamB.server().shutdown();
            }
        }
    }

    // ------------------------------------------------------------------ 组装

    private static FerryConfig config(int upstreamPort, boolean extraModel) {
        return ConfigLoader.load(""
                + "services:\n"
                + "  - name: only\n"
                + "    base-url: http://127.0.0.1:" + upstreamPort + "/v1\n"
                + "model-apis:\n"
                + "  - name: chat\n"
                + "    api-keys:\n"
                + "      - test-client\n"
                + "    models:\n"
                + "      - name: public-model\n"
                + "        providers:\n"
                + "          - service: only\n"
                + (extraModel ? ""
                + "      - name: extra-model\n"
                + "        providers:\n"
                + "          - service: only\n" : ""));
    }

    private static int freePort() throws IOException {
        ServerSocket socket = new ServerSocket(0);
        try {
            return socket.getLocalPort();
        } finally {
            socket.close();
        }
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
     * 慢流式连接（simulate_disconnect 让上游持续写），返回后连接保持打开。
     */
    private static HttpURLConnection openStreaming(int port) throws Exception {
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
            // 读到首块即可，连接保持由主线程支配
        }
        return connection;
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
        HttpResult result = new HttpResult(status, connection.getHeaderField("X-Mock-Provider"),
                new String(output.toByteArray(), UTF8));
        connection.disconnect();
        return result;
    }

    private static final class HttpResult {
        private final int status;
        private final String provider;
        private final String body;

        private HttpResult(int status, String provider, String body) {
            this.status = status;
            this.provider = provider;
            this.body = body;
        }
    }
}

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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

/**
 * POST /admin/reload：校验失败不动运行时；成功后原子替换（新路由生效、旧在途请求不受影响）。
 */
public class ReloadTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String ADMIN_KEY = "sk-admin-0001";

    @Test
    public void reloadSwapsRoutesAndKeepsOldRuntimeOnFailure() throws Exception {
        int upstreamA = freePort();
        int upstreamB = freePort();
        int gatewayPort = freePort();

        MockUpstream upstreamOld = null;
        MockUpstream upstreamNew = null;
        Path configFile = null;
        GatewayTestHarness harness = null;
        String originalProperty = System.getProperty("ferry.config");
        try {
            upstreamOld = MockUpstream.start(upstreamA, "old-upstream", false);
            upstreamNew = MockUpstream.start(upstreamB, "new-upstream", false);
            configFile = Files.createTempFile("ferry-reload", ".yaml");
            configFile.toFile().deleteOnExit();
            writeConfig(configFile, "v1", "http://127.0.0.1:" + upstreamA + "/v1");
            System.setProperty("ferry.config", configFile.toString());

            FerryConfig config = ConfigLoader.loadFile(configFile);
            harness = start(gatewayPort, config);

            // v1: public-model -> old-upstream
            HttpResult before = post(gatewayPort, "{\"model\":\"public-model\"}");
            Assert.assertEquals(200, before.status);
            Assert.assertEquals("old-upstream", before.provider);

            // 坏配置 reload：400，运行时不变
            writeConfig(configFile, "bad", "http://127.0.0.1:" + upstreamA + "/v1");
            HttpResult bad = postAdmin(gatewayPort, "/admin/reload", "{}");
            Assert.assertEquals(400, bad.status);
            Assert.assertFalse(JSON.parseObject(bad.body).getBooleanValue("success"));
            Assert.assertTrue(bad.body.contains("model-apis"));
            HttpResult stillOld = post(gatewayPort, "{\"model\":\"public-model\"}");
            Assert.assertEquals("坏配置 reload 后运行时应保持原状", 200, stillOld.status);
            Assert.assertEquals("old-upstream", stillOld.provider);

            // 好配置 reload：服务换址 + 新增模型
            writeConfig(configFile, "v2", "http://127.0.0.1:" + upstreamB + "/v1");
            HttpResult reload = postAdmin(gatewayPort, "/admin/reload", "{}");
            Assert.assertEquals(200, reload.status);
            Assert.assertTrue(reload.body, JSON.parseObject(reload.body).getBooleanValue("success"));

            HttpResult after = post(gatewayPort, "{\"model\":\"public-model\"}");
            Assert.assertEquals(200, after.status);
            Assert.assertEquals("reload 后应走新上游", "new-upstream", after.provider);

            HttpResult added = post(gatewayPort, "{\"model\":\"extra-model\"}");
            Assert.assertEquals("reload 新增的模型应可用", 200, added.status);
            Assert.assertEquals("new-upstream", added.provider);

            // 管理面视图跟随新配置
            HttpResult configView = getAdmin(gatewayPort, "/admin/config");
            Assert.assertTrue(configView.body.contains(":" + upstreamB));
            HttpResult status = getAdmin(gatewayPort, "/admin/status");
            Assert.assertTrue(JSON.parseObject(status.body).getBooleanValue("ready"));
        } finally {
            System.clearProperty("ferry.config");
            if (originalProperty != null) {
                System.setProperty("ferry.config", originalProperty);
            }
            if (harness != null) {
                harness.shutdown();
            }
            if (upstreamOld != null) {
                upstreamOld.server().shutdown();
            }
            if (upstreamNew != null) {
                upstreamNew.server().shutdown();
            }
            if (configFile != null) {
                Files.deleteIfExists(configFile);
            }
        }
    }

    @Test
    public void inflightStreamingRequestSurvivesReload() throws Exception {
        int upstreamA = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        Path configFile = null;
        GatewayTestHarness harness = null;
        String originalProperty = System.getProperty("ferry.config");
        final AtomicReference<HttpURLConnection> streaming = new AtomicReference<HttpURLConnection>();
        try {
            upstream = MockUpstream.start(upstreamA, "stream-upstream", false);
            configFile = Files.createTempFile("ferry-reload", ".yaml");
            configFile.toFile().deleteOnExit();
            writeConfig(configFile, "v1", "http://127.0.0.1:" + upstreamA + "/v1");
            System.setProperty("ferry.config", configFile.toString());

            FerryConfig config = ConfigLoader.loadFile(configFile);
            harness = start(gatewayPort, config);

            // 占住一个慢流式请求（上游持续写）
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
                    upstream.awaitStreamingRequest(10, java.util.concurrent.TimeUnit.SECONDS));

            // reload（同一份配置重新装载，连接池换代）
            HttpResult reload = postAdmin(gatewayPort, "/admin/reload", "{}");
            Assert.assertEquals(200, reload.status);

            // 在途流继续送达：reload 没有切断旧连接
            HttpURLConnection connection = streaming.get();
            Assert.assertNotNull("流式连接应已建立", connection);
            InputStream input = connection.getInputStream();
            byte[] buffer = new byte[512];
            int read = input.read(buffer);
            Assert.assertTrue("reload 后在途流应继续有数据", read > 0);
            connection.disconnect();
            holder.join(1000);
        } finally {
            System.clearProperty("ferry.config");
            if (originalProperty != null) {
                System.setProperty("ferry.config", originalProperty);
            }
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
            if (configFile != null) {
                Files.deleteIfExists(configFile);
            }
        }
    }

    // ------------------------------------------------------------------ 组装

    private static void writeConfig(Path file, String version, String baseUrl) throws IOException {
        String yaml;
        if ("bad".equals(version)) {
            // model-apis 缺失 -> 校验失败（reload 必须拒绝且不动运行时）
            yaml = ""
                    + "services:\n"
                    + "  - name: only\n"
                    + "    base-url: " + baseUrl + "\n";
        } else {
            String extraModel = "v2".equals(version) ? ""
                    + "      - name: extra-model\n"
                    + "        providers:\n"
                    + "          - service: only\n" : "";
            yaml = ""
                    + "services:\n"
                    + "  - name: only\n"
                    + "    base-url: " + baseUrl + "\n"
                    + "model-apis:\n"
                    + "  - name: chat\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: public-model\n"
                    + "        providers:\n"
                    + "          - service: only\n"
                    + extraModel
                    + "admin:\n"
                    + "  api-keys:\n"
                    + "    - " + ADMIN_KEY + "\n";
        }
        Files.write(file, yaml.getBytes(StandardCharsets.UTF_8));
    }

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

    private static HttpResult postAdmin(int port, String path, String payload) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Authorization", "Bearer " + ADMIN_KEY);
        OutputStream out = connection.getOutputStream();
        out.write(payload.getBytes(UTF8));
        out.close();
        return execute(connection);
    }

    private static HttpResult getAdmin(int port, String path) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Authorization", "Bearer " + ADMIN_KEY);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(15000);
        return execute(connection);
    }

    /**
     * 慢流式连接（持有不断开），返回后连接保持打开。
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

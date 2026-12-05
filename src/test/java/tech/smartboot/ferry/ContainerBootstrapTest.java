/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import com.alibaba.fastjson2.JSON;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;
import tech.smartboot.feat.cloud.FeatCloud;
import tech.smartboot.feat.core.server.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 真容器冒烟：{@code FeatCloud.cloudServer} 完整启动，验证注解装配链路——
 * @Controller/@Bean 的 CloudService 生成代码、@RequestMapping 返回 RouterHandler 的
 * 精确路由注册、数据面 {@code /*} 通配、依赖注入顺序（config → forwarder → registry →
 * routerTable → controllers）。这是"测试手工装配"与"容器装配行为等价"的最终防线。
 * <p>
 * 监听端口编译期烘入 feat.yaml（8080）；端口被占用（本地可能跑着实例）则跳过本测试。
 */
public class ContainerBootstrapTest {
    private static final int PORT = 8080;

    @Test
    public void containerBootsAdminAndDataPlane() throws Exception {
        assumePortFree();

        int upstreamPort = freePort();
        MockUpstream upstream = null;
        HttpServer server = null;
        Path configFile = null;
        String originalProperty = System.getProperty("ferry.config");
        try {
            upstream = MockUpstream.start(upstreamPort, "container-upstream", false);
            configFile = Files.createTempFile("ferry-container", ".yaml");
            configFile.toFile().deleteOnExit();
            Files.write(configFile, ( ""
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
                    + "admin:\n"
                    + "  api-keys:\n"
                    + "    - sk-admin-0001\n").getBytes(StandardCharsets.UTF_8));
            System.setProperty("ferry.config", configFile.toString());

            server = FeatCloud.cloudServer(opt -> opt.setPackages("tech.smartboot.ferry"));
            server.listen();

            // 健康端点：注解注册的精确路由
            Assert.assertEquals(200, get("/healthz", null).status);
            Assert.assertEquals(200, get("/readyz", null).status);

            // 管理面：鉴权 fail-closed + 带 key 可用
            Assert.assertEquals("无 key 视同不存在", 404, get("/admin/usage", null).status);
            Assert.assertEquals(404, get("/admin/usage", "sk-wrong").status);
            HttpResult usage = get("/admin/usage", "sk-admin-0001");
            Assert.assertEquals(200, usage.status);
            Assert.assertTrue(JSON.parseObject(usage.body).containsKey("routes"));

            // 数据面：/* 通配进 RouterTable，转发到上游
            HttpResult chat = post("/v1/chat/completions", "{\"model\":\"public-model\"}");
            Assert.assertEquals(200, chat.status);
            Assert.assertEquals("container-upstream", chat.provider);

            // 热更新：同一份配置重新装载也应成功（校验-换代-路由替换全链路）
            HttpResult reload = post("/admin/reload", "{}", "sk-admin-0001");
            Assert.assertEquals(200, reload.status);
            Assert.assertTrue(reload.body, JSON.parseObject(reload.body).getBooleanValue("success"));

            // 热更新后数据面照常
            Assert.assertEquals(200, post("/v1/chat/completions", "{\"model\":\"public-model\"}").status);
        } finally {
            System.clearProperty("ferry.config");
            if (originalProperty != null) {
                System.setProperty("ferry.config", originalProperty);
            }
            if (server != null) {
                server.shutdown();
            }
            if (upstream != null) {
                upstream.server().shutdown();
            }
            if (configFile != null) {
                Files.deleteIfExists(configFile);
            }
        }
    }

    private static void assumePortFree() {
        try {
            ServerSocket probe = new ServerSocket(PORT);
            probe.close();
        } catch (IOException e) {
            Assume.assumeNoException("端口 " + PORT + " 被占用（本地可能有实例在跑），跳过容器冒烟", e);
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

    private static HttpResult get(String path, String adminKey) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + PORT + path).openConnection();
        connection.setRequestMethod("GET");
        if (adminKey != null) {
            connection.setRequestProperty("Authorization", "Bearer " + adminKey);
        }
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        return execute(connection);
    }

    private static HttpResult post(String path, String payload) throws Exception {
        return post(path, payload, null);
    }

    private static HttpResult post(String path, String payload, String adminKey) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + PORT + path).openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        if (adminKey != null) {
            connection.setRequestProperty("Authorization", "Bearer " + adminKey);
        }
        if (payload != null) {
            connection.setRequestProperty("Content-Type", "application/json");
            OutputStream out = connection.getOutputStream();
            out.write(payload.getBytes(StandardCharsets.UTF_8));
            out.close();
        }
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
        HttpResult result = new HttpResult(status, connection.getHeaderField("X-Mock-Provider"),
                new String(output.toByteArray(), StandardCharsets.UTF_8));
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

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;
import tech.smartboot.feat.cloud.FeatCloud;
import tech.smartboot.feat.core.server.HttpServer;
import tech.smartboot.ferry.core.config.ConfigException;
import tech.smartboot.ferry.core.config.ConfigLoader;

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
 * @Controller/@Bean 的 CloudService 生成代码、@RequestMapping 返回值方法的分发与序列化、
 * @Interceptors 鉴权拦截器、RouterHandler 精确路由（健康/console）、数据面 {@code /*} 通配、
 * 依赖注入顺序。这是"测试手工装配"与"容器装配行为等价"的最终防线，也是管理面
 * HTTP 层（普通值返回方法无法用 Router 手工装配）的唯一覆盖。
 * <p>
 * 监听端口编译期烘入 feat.yaml（8080）；端口被占用（本地可能跑着实例）则跳过本测试。
 */
public class ContainerBootstrapTest {
    private static final int PORT = 8080;

    @Test
    public void containerServesHealthAdminAndDataPlane() throws Exception {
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
            writeConfig(configFile, upstreamPort, false);
            System.setProperty("ferry.config", configFile.toString());

            server = FeatCloud.cloudServer(opt -> opt.setPackages("tech.smartboot.ferry"));
            server.listen();

            // 健康端点：RouterHandler 精确路由
            Assert.assertEquals(200, get("/healthz", null).status);
            Assert.assertEquals(200, get("/readyz", null).status);

            // 管理面鉴权（拦截器）：fail-closed，错误/缺失 key 一律 404
            Assert.assertEquals("无 key 视同不存在", 404, get("/admin/usage", null).status);
            Assert.assertEquals("错 key 视同不存在", 404, get("/admin/usage", "sk-wrong").status);

            // usage：普通方法返回 JSONObject，框架序列化
            HttpResult usage = get("/admin/usage", "sk-admin-0001");
            Assert.assertEquals(200, usage.status);
            Assert.assertTrue(JSON.parseObject(usage.body).containsKey("routes"));

            // metrics：普通方法返回 String → text/plain
            HttpResult metrics = get("/admin/metrics", "sk-admin-0001");
            Assert.assertEquals(200, metrics.status);
            Assert.assertTrue(metrics.contentType, metrics.contentType.startsWith("text/plain"));

            // console：RouterHandler 原始 HTML
            HttpResult console = get("/admin/console", null);
            Assert.assertEquals(200, console.status);
            Assert.assertTrue(console.contentType, console.contentType.startsWith("text/html"));
            Assert.assertTrue(console.body.contains("Ferry"));

            // 数据面：/* 通配进 RouterTable，转发到上游
            HttpResult chat = post("/v1/chat/completions", "{\"model\":\"public-model\"}", null);
            Assert.assertEquals(200, chat.status);
            Assert.assertEquals("container-upstream", chat.provider);

            // 转发之后 usage 里能看到 token 归集
            JSONObject route = JSON.parseObject(get("/admin/usage", "sk-admin-0001").body)
                    .getJSONArray("routes").getJSONObject(0);
            Assert.assertEquals(1L, route.getLongValue("requests"));
            Assert.assertEquals(3L, route.getLongValue("promptTokens"));

            // 坏配置 reload：400（HttpException），运行时不变
            writeInvalidConfig(configFile);
            HttpResult bad = post("/admin/reload", "{}", "sk-admin-0001");
            Assert.assertEquals(400, bad.status);
            Assert.assertEquals("坏配置 reload 后运行时应保持原状", 200,
                    post("/v1/chat/completions", "{\"model\":\"public-model\"}", null).status);

            // 好配置 reload：200 + 新增模型路由生效
            writeConfig(configFile, upstreamPort, true);
            HttpResult reload = post("/admin/reload", "{}", "sk-admin-0001");
            Assert.assertEquals(200, reload.status);
            Assert.assertTrue(reload.body, JSON.parseObject(reload.body).getBooleanValue("success"));
            Assert.assertEquals("reload 后新增模型可用", 200,
                    post("/v1/chat/completions", "{\"model\":\"extra-model\"}", null).status);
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

    /**
     * 完整配置：extraModel=true 时多一个模型条目（验证 reload 后新模型路由生效）。
     */
    private static void writeConfig(Path file, int upstreamPort, boolean extraModel) throws IOException {
        Files.write(file, ( ""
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
                + "          - service: only\n" : "")
                + "admin:\n"
                + "  api-keys:\n"
                + "    - sk-admin-0001\n").getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 非法配置（缺 model-apis）：reload 必须拒绝且不动运行时。
     */
    private static void writeInvalidConfig(Path file) throws IOException {
        Files.write(file, ( ""
                + "services:\n"
                + "  - name: only\n"
                + "    base-url: http://127.0.0.1:1/v1\n").getBytes(StandardCharsets.UTF_8));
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
                connection.getHeaderField("Content-Type"),
                new String(output.toByteArray(), StandardCharsets.UTF_8));
        connection.disconnect();
        return result;
    }

    private static final class HttpResult {
        private final int status;
        private final String provider;
        private final String contentType;
        private final String body;

        private HttpResult(int status, String provider, String contentType, String body) {
            this.status = status;
            this.provider = provider;
            this.contentType = contentType == null ? "" : contentType;
            this.body = body;
        }
    }
}

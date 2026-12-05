/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

import org.junit.Assert;
import org.junit.Test;
import tech.smartboot.feat.Feat;
import tech.smartboot.feat.core.server.HttpServer;
import tech.smartboot.feat.core.server.ServerOptions;
import tech.smartboot.feat.router.Router;
import tech.smartboot.ferry.MockUpstream;
import tech.smartboot.ferry.core.config.ConfigLoader;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.controller.forward.Forwarder;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.Charset;

/**
 * 传输层专项：chunked 请求体、gzip 上游响应、零长度响应体。
 * 三者都是真实客户端会遇到的形态，透传路径必须不挑食。
 */
public class EdgeCaseForwardingTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /**
     * 客户端不带 Content-Length、用 Transfer-Encoding: chunked 发请求体。
     * 断言网关完整读完 chunked 体并正常路由转发。
     */
    @Test
    public void forwardsChunkedRequestBody() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        HttpServer gateway = null;
        ProviderRegistry registry = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "chunked-target", false);

            FerryConfig config = ConfigLoader.load(""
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
                    + "          - service: only\n");
            registry = startRegistry(config);
            gateway = startGateway(gatewayPort, config, registry);

            HttpURLConnection connection = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + gatewayPort + "/v1/chat/completions").openConnection();
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setChunkedStreamingMode(1024);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Authorization", "Bearer test-client");
            OutputStream out = connection.getOutputStream();
            out.write("{\"model\":\"public-model\",\"stream\":false,\"note\":\"chunked\"}".getBytes(UTF8));
            out.close();

            Assert.assertEquals(200, connection.getResponseCode());
            String body = readAll(connection);
            connection.disconnect();
            Assert.assertTrue("chunked 请求体应被完整转发", body.contains("\"model\":\"public-model\""));
            Assert.assertTrue("上游应收到完整请求体", upstream.lastBody().contains("\"note\":\"chunked\""));
        } finally {
            closeAll(gateway, upstream, registry);
        }
    }

    /**
     * 上游返回 gzip 编码响应：Feat HttpClient 会自动解压，onResponseBody 收到的是明文字节。
     * 网关必须把 Content-Encoding 头剥掉再回写——"明文体 + gzip 头"会让客户端二次解压失败。
     * 客户端收到的应是可直接解析的明文 JSON。
     */
    @Test
    public void relaysGzipUpstreamResponse() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        HttpServer gateway = null;
        ProviderRegistry registry = null;
        try {
            upstream = MockUpstream.startGzip(upstreamPort, "gzip-target");

            FerryConfig config = ConfigLoader.load(""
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
                    + "          - service: only\n");
            registry = startRegistry(config);
            gateway = startGateway(gatewayPort, config, registry);

            HttpURLConnection connection = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + gatewayPort + "/v1/chat/completions").openConnection();
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Authorization", "Bearer test-client");
            // identity：不让 HttpURLConnection 透明处理压缩，验证网关输出的就是最终可读内容
            connection.setRequestProperty("Accept-Encoding", "identity");
            OutputStream out = connection.getOutputStream();
            out.write("{\"model\":\"public-model\"}".getBytes(UTF8));
            out.close();

            Assert.assertEquals(200, connection.getResponseCode());
            Assert.assertNull("Content-Encoding 必须剥离（体已被框架解压成明文）",
                    connection.getHeaderField("Content-Encoding"));
            String body = readAll(connection);
            connection.disconnect();
            Assert.assertTrue("客户端应直接拿到明文 JSON", body.contains("\"model\":\"public-model\""));
        } finally {
            closeAll(gateway, upstream, registry);
        }
    }

    /**
     * 上游返回 200 + 零长度响应体：网关应原样回 200 空体，不报错、不挂起、不补写内容。
     */
    @Test
    public void relaysZeroLengthResponseBody() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        HttpServer gateway = null;
        ProviderRegistry registry = null;
        try {
            upstream = MockUpstream.startEmptyBody(upstreamPort, "empty-target");

            FerryConfig config = ConfigLoader.load(""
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
                    + "          - service: only\n");
            registry = startRegistry(config);
            gateway = startGateway(gatewayPort, config, registry);

            HttpURLConnection connection = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + gatewayPort + "/v1/chat/completions").openConnection();
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Authorization", "Bearer test-client");
            OutputStream out = connection.getOutputStream();
            out.write("{\"model\":\"public-model\"}".getBytes(UTF8));
            out.close();

            Assert.assertEquals(200, connection.getResponseCode());
            byte[] body = readAllBytes(connection);
            connection.disconnect();
            Assert.assertEquals("零长度响应体应原样到达（空体 + 200）", 0, body.length);
        } finally {
            closeAll(gateway, upstream, registry);
        }
    }

    // ------------------------------------------------------------------ 组装

    private static ProviderRegistry startRegistry(FerryConfig config) {
        ProviderRegistry registry = new ProviderRegistry();
        registry.setConfig(config);
        registry.init();
        return registry;
    }

    private static HttpServer startGateway(int port, FerryConfig config, ProviderRegistry registry) {
        Forwarder forwarder = new Forwarder();
        forwarder.setProviderRegistry(registry);
        Router router = new Router();
        router.route("/v1/chat/completions", new ModelApiHandler(forwarder, config.modelApis().get(0)));
        ServerOptions options = new ServerOptions();
        options.host("127.0.0.1").port(port);
        HttpServer gateway = Feat.httpServer(options).httpHandler(router);
        gateway.listen();
        return gateway;
    }

    private static void closeAll(HttpServer gateway, MockUpstream upstream, ProviderRegistry registry) {
        if (gateway != null) {
            gateway.shutdown();
        }
        if (upstream != null) {
            upstream.server().shutdown();
        }
        if (registry != null) {
            registry.close();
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

    private static String readAll(HttpURLConnection connection) throws IOException {
        return new String(readAllBytes(connection), UTF8);
    }

    private static byte[] readAllBytes(HttpURLConnection connection) throws IOException {
        InputStream input = connection.getResponseCode() >= 400
                ? connection.getErrorStream() : connection.getInputStream();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        if (input != null) {
            byte[] buffer = new byte[1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
            input.close();
        }
        return output.toByteArray();
    }
}

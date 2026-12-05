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
 * /v1/completions 与 /v1/embeddings 的转发覆盖：端点映射、模型名改写、
 * 请求体透传与降级逻辑同 /v1/chat/completions 一条链路。
 */
public class OpenAiEndpointsTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    @Test
    public void forwardsTextCompletions() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        HttpServer gateway = null;
        ProviderRegistry registry = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "text", false);

            FerryConfig config = ConfigLoader.load(config("public-model", "upstream-model", upstreamPort));
            registry = startRegistry(config);
            gateway = startGateway(gatewayPort, config, registry);

            HttpResult result = post(gatewayPort, "/v1/completions",
                    "{\"model\":\"public-model\",\"prompt\":\"hello\",\"temperature\":0.3}");
            Assert.assertEquals(200, result.status);
            Assert.assertTrue("上游应收到 /completions 端点", upstream.lastPath().endsWith("/v1/completions"));
            Assert.assertTrue("响应体应原样透传", result.body.contains("text_completion"));
            Assert.assertTrue("模型名应改写为上游名", upstream.lastBody().contains("\"model\":\"upstream-model\""));
            Assert.assertTrue("非 model 字段应透传", upstream.lastBody().contains("\"prompt\":\"hello\""));
            Assert.assertTrue("非 model 字段应透传", upstream.lastBody().contains("\"temperature\":0.3"));
        } finally {
            closeAll(gateway, upstream, registry);
        }
    }

    @Test
    public void forwardsEmbeddings() throws Exception {
        int upstreamPort = freePort();
        int gatewayPort = freePort();

        MockUpstream upstream = null;
        HttpServer gateway = null;
        ProviderRegistry registry = null;
        try {
            upstream = MockUpstream.start(upstreamPort, "embed", false);

            FerryConfig config = ConfigLoader.load(config("embed-model", "bge-m3", upstreamPort));
            registry = startRegistry(config);
            gateway = startGateway(gatewayPort, config, registry);

            HttpResult result = post(gatewayPort, "/v1/embeddings",
                    "{\"model\":\"embed-model\",\"input\":\"hello\",\"encoding_format\":\"float\"}");
            Assert.assertEquals(200, result.status);
            Assert.assertTrue("上游应收到 /embeddings 端点", upstream.lastPath().endsWith("/v1/embeddings"));
            Assert.assertTrue("响应体应原样透传", result.body.contains("embedding"));
            Assert.assertTrue("模型名应改写为上游名", upstream.lastBody().contains("\"model\":\"bge-m3\""));
            Assert.assertTrue("非 model 字段应透传", upstream.lastBody().contains("\"input\":\"hello\""));
            Assert.assertTrue("非 model 字段应透传", upstream.lastBody().contains("encoding_format"));
        } finally {
            closeAll(gateway, upstream, registry);
        }
    }

    @Test
    public void embeddingsFallsBackLikeChat() throws Exception {
        int failedPort = freePort();
        int healthyPort = freePort();
        int gatewayPort = freePort();

        MockUpstream failed = null;
        MockUpstream healthy = null;
        HttpServer gateway = null;
        ProviderRegistry registry = null;
        try {
            failed = MockUpstream.start(failedPort, "embed-fail", false, 500);
            healthy = MockUpstream.start(healthyPort, "embed-healthy", false);

            FerryConfig config = ConfigLoader.load(""
                    + "services:\n"
                    + "  - name: primary\n"
                    + "    base-url: http://127.0.0.1:" + failedPort + "/v1\n"
                    + "  - name: backup\n"
                    + "    base-url: http://127.0.0.1:" + healthyPort + "/v1\n"
                    + "model-apis:\n"
                    + "  - name: chat\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: embed-model\n"
                    + "        providers:\n"
                    + "          - service: primary\n"
                    + "            weight: 100\n"
                    + "          - service: backup\n"
                    + "            weight: 1\n");
            registry = startRegistry(config);
            gateway = startGateway(gatewayPort, config, registry);

            HttpResult result = post(gatewayPort, "/v1/embeddings", "{\"model\":\"embed-model\",\"input\":\"hi\"}");
            Assert.assertEquals("embeddings 端点同样享受候选降级", 200, result.status);
            Assert.assertTrue("降级后的上游应收到 /v1/embeddings",
                    healthy.lastPath().endsWith("/v1/embeddings"));
            Assert.assertTrue(result.body.contains("embedding"));
        } finally {
            if (gateway != null) {
                gateway.shutdown();
            }
            if (failed != null) {
                failed.server().shutdown();
            }
            if (healthy != null) {
                healthy.server().shutdown();
            }
            if (registry != null) {
                registry.close();
            }
        }
    }

    // ------------------------------------------------------------------ 组装

    private static String config(String publicModel, String upstreamModel, int upstreamPort) {
        return ""
                + "services:\n"
                + "  - name: only\n"
                + "    base-url: http://127.0.0.1:" + upstreamPort + "/v1\n"
                + "model-apis:\n"
                + "  - name: chat\n"
                + "    api-keys:\n"
                + "      - test-client\n"
                + "    models:\n"
                + "      - name: " + publicModel + "\n"
                + "        providers:\n"
                + "          - service: only\n"
                + "            model: " + upstreamModel + "\n";
    }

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
        router.route("/v1/completions", new ModelApiHandler(forwarder, config.modelApis().get(0)));
        router.route("/v1/embeddings", new ModelApiHandler(forwarder, config.modelApis().get(0)));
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
        connection.disconnect();
        return new HttpResult(status, new String(output.toByteArray(), UTF8));
    }

    private static final class HttpResult {
        private final int status;
        private final String body;

        private HttpResult(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }
}

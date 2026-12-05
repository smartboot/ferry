/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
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
import java.io.InputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Exercises the actual HTTP request path: downstream -> Ferry -> upstream.
 */
public class GatewayForwardingTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    @Test
    public void forwardsJsonAndSseThroughFallbackProvider() throws Exception {
        int[] ports = freePorts(3);
        int failedUpstreamPort = ports[0];
        int healthyUpstreamPort = ports[1];
        int gatewayPort = ports[2];

        MockUpstream failedUpstream = null;
        MockUpstream healthyUpstream = null;
        HttpServer gateway = null;
        ProviderRegistry registry = null;
        try {
            failedUpstream = MockUpstream.start(failedUpstreamPort, "failed", true);
            healthyUpstream = MockUpstream.start(healthyUpstreamPort, "healthy", false);

            String yaml = ""
                    + "services:\n"
                    + "  - name: unavailable\n"
                    + "    base-url: http://127.0.0.1:" + failedUpstreamPort + "/v1\n"
                    + "  - name: backup\n"
                    + "    base-url: http://127.0.0.1:" + healthyUpstreamPort + "/v1\n"
                    + "model-apis:\n"
                    + "  - name: chat\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: public-model\n"
                    + "        providers:\n"
                    + "          - service: unavailable\n"
                    + "            model: unavailable-model\n"
                    + "    fallback:\n"
                    + "      - service: backup\n"
                    + "        model: upstream-model\n";
            FerryConfig config = ConfigLoader.load(yaml);
            registry = new ProviderRegistry();
            registry.setConfig(config);
            registry.init();

            Forwarder forwarder = new Forwarder();
            forwarder.setProviderRegistry(registry);
            GatewayController controller = new GatewayController();
            controller.setProviderRegistry(registry);
            Router router = new Router();
            router.route("/healthz", controller.healthHandler(false));
            router.route("/readyz", controller.healthHandler(true));
            router.route("/v1/chat/completions", new ModelApiHandler(forwarder, config.modelApis().get(0)));
            router.route("/v1/models", new ModelApiHandler(forwarder, config.modelApis().get(0)));

            ServerOptions options = new ServerOptions();
            options.host("127.0.0.1").port(gatewayPort);
            gateway = Feat.httpServer(options).httpHandler(router);
            gateway.listen();

            Assert.assertEquals(200, get(gatewayPort, "/healthz").status);
            Assert.assertEquals(200, get(gatewayPort, "/readyz").status);
            HttpResult models = get(gatewayPort, "/v1/models");
            Assert.assertEquals(200, models.status);
            Assert.assertTrue(models.body.contains("public-model"));
            Assert.assertEquals(401, post(gatewayPort, "{\"model\":\"public-model\"}", null).status);
            Assert.assertEquals(415, post(gatewayPort, "{\"model\":\"public-model\"}", "test-client", "text/plain").status);

            String jsonRequest = "{\"model\":\"public-model\",\"stream\":false,"
                    + "\"temperature\":0.2,\"vendor_extension\":{\"trace\":\"keep-me\"}}";
            HttpResult json = post(gatewayPort, jsonRequest);
            Assert.assertEquals(200, json.status);
            Assert.assertTrue(json.body.contains("\"model\":\"upstream-model\""));
            Assert.assertEquals("healthy", json.provider);
            Assert.assertTrue(healthyUpstream.lastBody().contains("\"temperature\":0.2"));
            Assert.assertTrue(healthyUpstream.lastBody().contains("\"vendor_extension\""));
            Assert.assertTrue(healthyUpstream.lastBody().contains("keep-me"));

            String sseRequest = "{\"model\":\"public-model\",\"stream\":true,"
                    + "\"vendor_extension\":{\"trace\":\"sse\"}}";
            HttpResult sse = post(gatewayPort, sseRequest);
            Assert.assertEquals(200, sse.status);
            Assert.assertTrue(sse.contentType.startsWith("text/event-stream"));
            Assert.assertTrue(sse.body.contains("\"choices\":[]"));
            Assert.assertTrue(sse.body.contains("data: [DONE]"));
            Assert.assertTrue(sse.body.contains("\"model\":\"upstream-model\""));

            ExecutorService requests = Executors.newFixedThreadPool(6);
            try {
                List<Future<HttpResult>> concurrent = new ArrayList<Future<HttpResult>>();
                for (int i = 0; i < 6; i++) {
                    final int requestId = i;
                    concurrent.add(requests.submit(new Callable<HttpResult>() {
                        @Override
                        public HttpResult call() throws Exception {
                            return post(gatewayPort, "{\"model\":\"public-model\",\"request_id\":"
                                    + requestId + "}");
                        }
                    }));
                }
                for (Future<HttpResult> result : concurrent) {
                    HttpResult response = result.get();
                    Assert.assertEquals(200, response.status);
                    Assert.assertTrue(response.body.contains("\"model\":\"upstream-model\""));
                }
            } finally {
                requests.shutdownNow();
            }

            disconnectStreamingClient(gatewayPort);
            Assert.assertTrue("mock upstream did not receive the streaming request",
                    healthyUpstream.awaitStreamingRequest(5, TimeUnit.SECONDS));
            Assert.assertTrue("gateway did not cancel the upstream stream after client disconnect",
                    healthyUpstream.awaitStreamingClientDisconnect(10, TimeUnit.SECONDS));

            HttpResult interruptedSse = post(gatewayPort,
                    "{\"model\":\"public-model\",\"stream\":true,\"simulate_upstream_interrupt\":true}");
            Assert.assertEquals(200, interruptedSse.status);
            Assert.assertTrue(interruptedSse.body.contains("\"content\":\"partial\""));
            Assert.assertTrue(interruptedSse.body.contains("upstream stream ended before [DONE]"));
            Assert.assertFalse(interruptedSse.body.contains("data: [DONE]"));

            char[] oversizedBody = new char[8 * 1024 * 1024 + 1];
            Arrays.fill(oversizedBody, (char) 120);
            HttpResult oversized = post(gatewayPort, new String(oversizedBody));
            Assert.assertEquals(413, oversized.status);

            registry.close();
            Assert.assertEquals(200, get(gatewayPort, "/healthz").status);
            Assert.assertEquals(503, get(gatewayPort, "/readyz").status);
        } finally {
            if (gateway != null) {
                gateway.shutdown();
            }
            if (failedUpstream != null) {
                failedUpstream.server().shutdown();
            }
            if (healthyUpstream != null) {
                healthyUpstream.server().shutdown();
            }
            if (registry != null) {
                registry.close();
            }
        }
    }

    /**
     * Primary returns 429 (retryable); gateway must switch to backup and succeed.
     */
    @Test
    public void fallsBackWhenPrimaryReturns429() throws Exception {
        int[] ports = freePorts(3);
        int rateLimitedPort = ports[0];
        int healthyPort = ports[1];
        int gatewayPort = ports[2];

        MockUpstream rateLimited = null;
        MockUpstream healthy = null;
        HttpServer gateway = null;
        ProviderRegistry registry = null;
        try {
            rateLimited = MockUpstream.start(rateLimitedPort, "rate-limited", false, 429);
            healthy = MockUpstream.start(healthyPort, "healthy", false);

            String yaml = ""
                    + "services:\n"
                    + "  - name: limited\n"
                    + "    base-url: http://127.0.0.1:" + rateLimitedPort + "/v1\n"
                    + "  - name: backup\n"
                    + "    base-url: http://127.0.0.1:" + healthyPort + "/v1\n"
                    + "model-apis:\n"
                    + "  - name: chat\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: public-model\n"
                    + "        providers:\n"
                    + "          - service: limited\n"
                    + "            model: limited-model\n"
                    + "            weight: 100\n"
                    + "          - service: backup\n"
                    + "            model: upstream-model\n"
                    + "            weight: 1\n";
            FerryConfig config = ConfigLoader.load(yaml);
            registry = new ProviderRegistry();
            registry.setConfig(config);
            registry.init();

            Forwarder forwarder = new Forwarder();
            forwarder.setProviderRegistry(registry);
            Router router = new Router();
            router.route("/v1/chat/completions", new ModelApiHandler(forwarder, config.modelApis().get(0)));

            ServerOptions options = new ServerOptions();
            options.host("127.0.0.1").port(gatewayPort);
            gateway = Feat.httpServer(options).httpHandler(router);
            gateway.listen();

            HttpResult result = post(gatewayPort, "{\"model\":\"public-model\",\"stream\":false}");
            Assert.assertEquals(200, result.status);
            Assert.assertEquals("healthy", result.provider);
            Assert.assertTrue(result.body.contains("\"model\":\"upstream-model\""));
            Assert.assertTrue("rate-limited upstream should have been contacted",
                    rateLimited.lastBody().contains("public-model") || rateLimited.lastBody().contains("limited-model"));
        } finally {
            if (gateway != null) {
                gateway.shutdown();
            }
            if (rateLimited != null) {
                rateLimited.server().shutdown();
            }
            if (healthy != null) {
                healthy.server().shutdown();
            }
            if (registry != null) {
                registry.close();
            }
        }
    }

    /**
     * Every candidate fails: client must receive a gateway error, not hang.
     */
    @Test
    public void returnsGatewayErrorWhenAllCandidatesFail() throws Exception {
        int[] ports = freePorts(3);
        int firstPort = ports[0];
        int secondPort = ports[1];
        int gatewayPort = ports[2];

        MockUpstream first = null;
        MockUpstream second = null;
        HttpServer gateway = null;
        ProviderRegistry registry = null;
        try {
            first = MockUpstream.start(firstPort, "first", false, 500);
            second = MockUpstream.start(secondPort, "second", false, 503);

            String yaml = ""
                    + "services:\n"
                    + "  - name: first\n"
                    + "    base-url: http://127.0.0.1:" + firstPort + "/v1\n"
                    + "  - name: second\n"
                    + "    base-url: http://127.0.0.1:" + secondPort + "/v1\n"
                    + "model-apis:\n"
                    + "  - name: chat\n"
                    + "    api-keys:\n"
                    + "      - test-client\n"
                    + "    models:\n"
                    + "      - name: public-model\n"
                    + "        providers:\n"
                    + "          - service: first\n"
                    + "            model: model-a\n"
                    + "          - service: second\n"
                    + "            model: model-b\n";
            FerryConfig config = ConfigLoader.load(yaml);
            registry = new ProviderRegistry();
            registry.setConfig(config);
            registry.init();

            Forwarder forwarder = new Forwarder();
            forwarder.setProviderRegistry(registry);
            Router router = new Router();
            router.route("/v1/chat/completions", new ModelApiHandler(forwarder, config.modelApis().get(0)));

            ServerOptions options = new ServerOptions();
            options.host("127.0.0.1").port(gatewayPort);
            gateway = Feat.httpServer(options).httpHandler(router);
            gateway.listen();

            HttpResult result = post(gatewayPort, "{\"model\":\"public-model\",\"stream\":false}");
            // Last candidate's non-2xx body is relayed; client must not hang and must see an error.
            Assert.assertTrue("expected error status, got " + result.status, result.status >= 400);
            Assert.assertTrue(result.body.contains("error") || result.body.length() > 0);
        } finally {
            if (gateway != null) {
                gateway.shutdown();
            }
            if (first != null) {
                first.server().shutdown();
            }
            if (second != null) {
                second.server().shutdown();
            }
            if (registry != null) {
                registry.close();
            }
        }
    }

    private static HttpResult get(int port, String path) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Authorization", "Bearer test-client");
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        int status = connection.getResponseCode();
        InputStream input = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        if (input != null) {
            byte[] buffer = new byte[256];
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
            input.close();
        }
        HttpResult result = new HttpResult(status, connection.getHeaderField("X-Mock-Provider"),
                connection.getHeaderField("Content-Type"), new String(output.toByteArray(), UTF8));
        connection.disconnect();
        return result;
    }

    private static HttpResult post(int port, String payload) throws Exception {
        return post(port, payload, "test-client");
    }

    private static HttpResult post(int port, String payload, String apiKey) throws Exception {
        return post(port, payload, apiKey, "application/json");
    }

    private static HttpResult post(int port, String payload, String apiKey, String contentType) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + "/v1/chat/completions").openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("Content-Type", contentType);
        if (apiKey != null) {
            connection.setRequestProperty("Authorization", "Bearer " + apiKey);
        }
        byte[] request = payload.getBytes(UTF8);
        connection.setFixedLengthStreamingMode(request.length);
        java.io.OutputStream requestStream = connection.getOutputStream();
        requestStream.write(request);
        requestStream.close();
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
                connection.getHeaderField("Content-Type"), new String(output.toByteArray(), UTF8));
        connection.disconnect();
        return result;
    }

    private static void disconnectStreamingClient(int port) throws Exception {
        String payload = "{\"model\":\"public-model\",\"stream\":true,\"simulate_disconnect\":true}";
        byte[] body = payload.getBytes(UTF8);
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(10000);
        try {
            java.io.OutputStream output = socket.getOutputStream();
            output.write(("POST /v1/chat/completions HTTP/1.1\r\n"
                    + "Host: 127.0.0.1\r\n"
                    + "Authorization: Bearer test-client\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Connection: close\r\n\r\n").getBytes(UTF8));
            output.write(body);
            output.flush();

            InputStream input = socket.getInputStream();
            ByteArrayOutputStream received = new ByteArrayOutputStream();
            byte[] buffer = new byte[256];
            while (received.size() < 65536) {
                int read = input.read(buffer);
                if (read < 0) {
                    throw new IOException("gateway closed before the first SSE event");
                }
                received.write(buffer, 0, read);
                if (new String(received.toByteArray(), UTF8).contains("data: ")) {
                    return;
                }
            }
            throw new IOException("first SSE event not received");
        } finally {
            socket.close();
        }
    }

    private static int[] freePorts(int count) throws Exception {
        ServerSocket[] sockets = new ServerSocket[count];
        int[] ports = new int[count];
        try {
            for (int i = 0; i < count; i++) {
                sockets[i] = new ServerSocket(0);
                ports[i] = sockets[i].getLocalPort();
            }
            return ports;
        } finally {
            for (ServerSocket socket : sockets) {
                if (socket != null) {
                    socket.close();
                }
            }
        }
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

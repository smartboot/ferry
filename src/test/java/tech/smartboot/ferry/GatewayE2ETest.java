/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import org.junit.AfterClass;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import tech.smartboot.feat.core.server.HttpServer;
import tech.smartboot.ferry.core.config.ConfigLoader;
import tech.smartboot.ferry.core.config.FerryConfig;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

/**
 * 端到端：真实起一个网关 + 两个假上游，验证"请求进来之后被路由到了哪里"。
 * <p>
 * 配置里故意放了三个 provider，其中 {@code broken} 指向一个没人监听的端口：
 * 它价格最低，cost-first 一定先选它，连接失败后必须自动降级到 {@code cheap}。
 * 这样一条用例同时覆盖了"选路"和"失败降级"。
 */
public class GatewayE2ETest {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int GATEWAY_PORT = 19180;
    private static final int CHEAP_PORT = 19181;
    private static final int STRONG_PORT = 19182;
    /** 故意不监听：验证连接失败后的降级 */
    private static final int BROKEN_PORT = 19183;

    private static final String CONFIG = ""
            + "server:\n"
            + "  port: " + GATEWAY_PORT + "\n"
            + "  max-body-size: 1MB\n"
            + "providers:\n"
            + "  - name: broken\n"
            + "    base-url: http://127.0.0.1:" + BROKEN_PORT + "/v1\n"
            + "    models: [tiny-model]\n"
            + "    price: {input: 0.01, output: 0.01}\n"
            + "  - name: cheap\n"
            + "    base-url: http://127.0.0.1:" + CHEAP_PORT + "/v1\n"
            + "    models: [small-model]\n"
            + "    weight: 100\n"
            + "    price: {input: 0.1, output: 0.2}\n"
            + "  - name: strong\n"
            + "    base-url: http://127.0.0.1:" + STRONG_PORT + "/v1\n"
            + "    models: [big-model]\n"
            + "    weight: 100\n"
            + "    price: {input: 10, output: 20}\n"
            + "routes:\n"
            + "  - name: default\n"
            + "    match: {path: /v1/chat/completions, model: auto}\n"
            + "    model: auto\n"
            + "    strategy: cost-first\n"
            + "    fallback: [strong]\n";

    private static HttpServer cheap;
    private static HttpServer strong;
    private static Ferry ferry;

    @BeforeClass
    public static void setUp() throws Exception {
        cheap = MockUpstream.start(CHEAP_PORT, "cheap", false);
        strong = MockUpstream.start(STRONG_PORT, "strong", false);
        FerryConfig config = ConfigLoader.load(CONFIG);
        ferry = Ferry.start(config, Paths.get("conf/ferry.yaml"));
    }

    @AfterClass
    public static void tearDown() {
        if (ferry != null) {
            ferry.stop();
        }
        if (cheap != null) {
            cheap.shutdown();
        }
        if (strong != null) {
            strong.shutdown();
        }
    }

    @Test
    public void aliasAutoPicksCheapestAndFallsBackOnConnectFailure() throws Exception {
        Resp resp = post("/v1/chat/completions", "{\"model\":\"auto\",\"messages\":[]}");
        Assert.assertEquals(200, resp.status);
        Assert.assertEquals("broken 连不上，必须降级到 cheap", "cheap", resp.header("x-ferry-provider"));
        Assert.assertTrue("上游收到的模型名应被改写成 cheap 声明的模型",
                resp.body.contains("\"model\":\"small-model\""));
        String chain = resp.header("x-ferry-route");
        Assert.assertNotNull(chain);
        Assert.assertTrue("降级链里应能看到 broken 在前、cheap 在后: " + chain,
                chain.contains("broken/tiny-model>cheap/small-model"));
    }

    @Test
    public void concreteModelGoesToItsProvider() throws Exception {
        Resp resp = post("/v1/chat/completions", "{\"model\":\"big-model\",\"messages\":[]}");
        Assert.assertEquals(200, resp.status);
        Assert.assertEquals("strong", resp.header("x-ferry-provider"));
        Assert.assertTrue(resp.body.contains("\"model\":\"big-model\""));
        Assert.assertTrue(resp.header("x-ferry-route").startsWith("route=direct"));
    }

    @Test
    public void unknownModelReturnsOpenAiStyle404() throws Exception {
        Resp resp = post("/v1/chat/completions", "{\"model\":\"ghost\",\"messages\":[]}");
        Assert.assertEquals(404, resp.status);
        Assert.assertTrue(resp.body.contains("model_not_found"));
    }

    @Test
    public void modelsEndpointExposesAliasesAndUpstreamModels() throws Exception {
        Resp resp = get("/v1/models");
        Assert.assertEquals(200, resp.status);
        Assert.assertTrue(resp.body.contains("\"auto\""));
        Assert.assertTrue(resp.body.contains("\"small-model\""));
        Assert.assertTrue(resp.body.contains("\"big-model\""));
        Assert.assertFalse("不该把 provider 名当模型暴露", resp.body.contains("\"cheap\""));
    }

    @Test
    public void streamingPassesThroughAndInjectsIncludeUsage() throws Exception {
        MockUpstream.lastUsageInjected = false;
        Resp resp = post("/v1/chat/completions",
                "{\"model\":\"auto\",\"messages\":[],\"stream\":true}");
        Assert.assertEquals(200, resp.status);
        Assert.assertTrue("Content-Type 必须原样透传",
                resp.header("content-type").contains("text/event-stream"));
        Assert.assertTrue("SSE 帧必须完整透传", resp.body.contains("data: [DONE]"));
        Assert.assertTrue("每个 chunk 都要到客户端", resp.body.contains("part2"));
        Assert.assertTrue("网关必须注入 stream_options.include_usage", MockUpstream.lastUsageInjected);
    }

    // ------------------------------------------------------------------ HTTP

    private static Resp post(String path, String body) throws IOException {
        HttpURLConnection conn = open("POST", path);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        OutputStream out = conn.getOutputStream();
        out.write(body.getBytes(UTF8));
        out.flush();
        out.close();
        return read(conn);
    }

    private static Resp get(String path) throws IOException {
        return read(open("GET", path));
    }

    private static HttpURLConnection open(String method, String path) throws IOException {
        URL url = new URL("http://127.0.0.1:" + GATEWAY_PORT + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(10000);
        return conn;
    }

    private static Resp read(HttpURLConnection conn) throws IOException {
        Resp resp = new Resp();
        resp.status = conn.getResponseCode();
        InputStream in = resp.status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        resp.body = in == null ? "" : drain(in);
        for (Map.Entry<String, List<String>> e : conn.getHeaderFields().entrySet()) {
            if (e.getKey() != null && !e.getValue().isEmpty()) {
                resp.headers.put(e.getKey().toLowerCase(), e.getValue().get(0));
            }
        }
        conn.disconnect();
        return resp;
    }

    private static String drain(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int read;
        while ((read = in.read(buf)) > 0) {
            out.write(buf, 0, read);
        }
        in.close();
        return new String(out.toByteArray(), UTF8);
    }

    private static final class Resp {
        private int status;
        private String body;
        private final Map<String, String> headers = new java.util.HashMap<String, String>();

        private String header(String name) {
            return headers.get(name.toLowerCase());
        }
    }
}

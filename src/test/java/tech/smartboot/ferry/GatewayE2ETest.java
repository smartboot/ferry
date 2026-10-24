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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 端到端：真实起一个网关 + 两个假上游，验证"请求进来之后被路由到了哪里"。
 * <p>
 * 变体池里 {@code broken} 指向一个没人监听的端口：它权重独大，一定是主选，
 * 连接失败后必须自动降级到 {@code cheap}。这样一条用例同时覆盖了"选路"和"失败降级"。
 */
public class GatewayE2ETest {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int GATEWAY_PORT = 19180;
    private static final int CHEAP_PORT = 19181;
    private static final int STRONG_PORT = 19182;
    /** 故意不监听：验证连接失败后的降级 */
    private static final int BROKEN_PORT = 19183;

    private static final String CONFIG = ""
            + "services:\n"
            + "  - name: broken\n"
            + "    base-url: http://127.0.0.1:" + BROKEN_PORT + "/v1\n"
            + "  - name: cheap\n"
            + "    base-url: http://127.0.0.1:" + CHEAP_PORT + "/v1\n"
            + "  - name: strong\n"
            + "    base-url: http://127.0.0.1:" + STRONG_PORT + "/v1\n"
            + "model-apis:\n"
            // 根入口：model=auto 的候选链 = broken（主选）> cheap > strong
            + "  - name: chat\n"
            + "    models:\n"
            + "      - name: auto\n"
            + "        providers:\n"
            + "          - service: broken\n"
            + "            model: tiny-model\n"
            + "            weight: 100\n"
            + "          - service: cheap\n"
            + "            model: small-model\n"
            + "            weight: 0\n"
            + "          - service: strong\n"
            + "            model: big-model\n"
            + "            weight: 0\n"
            // 内网入口：同名模型只走自建，验证 base-path 路由
            + "  - name: internal\n"
            + "    base-path: /internal\n"
            + "    models:\n"
            + "      - name: big-model\n"
            + "        providers:\n"
            + "          - service: strong\n"
            // 鉴权入口：头阶段就要 apiKey，非法请求不收 body
            + "  - name: secret\n"
            + "    base-path: /secret\n"
            + "    api-keys:\n"
            + "      - sk-secret-e2e-0001\n"
            + "    models:\n"
            + "      - name: big-model\n"
            + "        providers:\n"
            + "          - service: strong\n";

    private static HttpServer cheap;
    private static HttpServer strong;
    private static Ferry ferry;

    @BeforeClass
    public static void setUp() throws Exception {
        cheap = MockUpstream.start(CHEAP_PORT, "cheap", false);
        strong = MockUpstream.start(STRONG_PORT, "strong", false);
        // 配置装载在容器里（FerryConfigFactory），测试用系统属性指向各自的临时配置文件
        Path config = Files.createTempFile("ferry-e2e-", ".yaml");
        Files.write(config, CONFIG.getBytes(UTF8));
        System.setProperty("ferry.config", config.toString());
        ferry = Ferry.start(GATEWAY_PORT);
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
    public void autoPicksPrimaryAndFallsBackOnConnectFailure() throws Exception {
        Resp resp = post("/v1/chat/completions", "{\"model\":\"auto\",\"messages\":[]}");
        Assert.assertEquals(200, resp.status);
        Assert.assertEquals("broken 连不上，必须降级到 cheap", "cheap", resp.header("x-ferry-provider"));
        Assert.assertTrue("上游收到的模型名应被改写成 cheap 变体声明的模型",
                resp.body.contains("\"model\":\"small-model\""));
        String chain = resp.header("x-ferry-route");
        Assert.assertNotNull(chain);
        Assert.assertTrue("候选链里应能看到 broken 在前、cheap 在后: " + chain,
                chain.contains("broken/tiny-model>cheap/small-model"));
    }

    @Test
    public void basePathRoutesToItsOwnApi() throws Exception {
        Resp resp = post("/internal/v1/chat/completions", "{\"model\":\"big-model\",\"messages\":[]}");
        Assert.assertEquals(200, resp.status);
        Assert.assertEquals("strong", resp.header("x-ferry-provider"));
        Assert.assertTrue(resp.body.contains("\"model\":\"big-model\""));
        Assert.assertTrue("内网入口的路由头要带自己的 api 名: " + resp.header("x-ferry-route"),
                resp.header("x-ferry-route").startsWith("api=internal model=big-model"));
    }

    @Test
    public void unknownModelReturnsOpenAiStyle404() throws Exception {
        Resp resp = post("/v1/chat/completions", "{\"model\":\"ghost\",\"messages\":[]}");
        Assert.assertEquals(404, resp.status);
        Assert.assertTrue(resp.body.contains("model_not_found"));
        Assert.assertTrue("错误信息要把该入口可用的模型列出来",
                resp.body.contains("auto"));
    }

    @Test
    public void modelsEndpointListsModelsPerApi() throws Exception {
        Resp root = get("/v1/models");
        Assert.assertEquals(200, root.status);
        Assert.assertTrue("根入口只暴露自己的模型", root.body.contains("\"auto\""));
        Assert.assertFalse("内网入口的模型不该出现在根入口", root.body.contains("\"big-model\""));

        Resp internal = get("/internal/v1/models");
        Assert.assertEquals(200, internal.status);
        Assert.assertTrue(internal.body.contains("\"big-model\""));
        Assert.assertFalse("根入口的模型不该出现在内网入口", internal.body.contains("\"auto\""));
    }

    @Test
    public void unknownPathReturns404() throws Exception {
        Resp resp = get("/nope");
        Assert.assertEquals(404, resp.status);
        Assert.assertTrue(resp.body.contains("unknown_endpoint"));
    }

    @Test
    public void unimplementedEndpointReturns501() throws Exception {
        Resp resp = post("/v1/embeddings", "{\"model\":\"auto\"}");
        Assert.assertEquals(501, resp.status);
        Assert.assertTrue(resp.body.contains("not_implemented"));
    }

    // ------------------------------------------------------------------ 消费者鉴权（头阶段裁决）

    @Test
    public void missingApiKeyIsRejectedInHeaderStage() throws Exception {
        Resp resp = post("/secret/v1/chat/completions", "{\"model\":\"big-model\",\"messages\":[]}");
        Assert.assertEquals(401, resp.status);
        Assert.assertTrue(resp.body.contains("invalid_api_key"));
    }

    @Test
    public void wrongApiKeyIsRejected() throws Exception {
        Resp resp = post("/secret/v1/chat/completions", "{\"model\":\"big-model\",\"messages\":[]}",
                "Bearer sk-wrong");
        Assert.assertEquals(401, resp.status);
    }

    @Test
    public void validBearerKeyPasses() throws Exception {
        Resp resp = post("/secret/v1/chat/completions", "{\"model\":\"big-model\",\"messages\":[]}",
                "Bearer sk-secret-e2e-0001");
        Assert.assertEquals(200, resp.status);
        Assert.assertEquals("strong", resp.header("x-ferry-provider"));
    }

    @Test
    public void bareKeyWithoutBearerPrefixAlsoPasses() throws Exception {
        Resp resp = post("/secret/v1/chat/completions", "{\"model\":\"big-model\",\"messages\":[]}",
                "sk-secret-e2e-0001");
        Assert.assertEquals(200, resp.status);
    }

    @Test
    public void modelsEndpointIsAlsoProtected() throws Exception {
        Resp resp = get("/secret/v1/models");
        Assert.assertEquals(401, resp.status);
        Assert.assertTrue(resp.body.contains("invalid_api_key"));
    }

    @Test
    public void streamingPassesThroughAsSse() throws Exception {
        Resp resp = post("/v1/chat/completions",
                "{\"model\":\"auto\",\"messages\":[],\"stream\":true}");
        Assert.assertEquals(200, resp.status);
        Assert.assertTrue("Content-Type 必须原样透传",
                resp.header("content-type").contains("text/event-stream"));
        Assert.assertTrue("SSE 帧必须完整透传", resp.body.contains("data: [DONE]"));
        Assert.assertTrue("每个 chunk 都要到客户端", resp.body.contains("part2"));
        Assert.assertTrue("usage 帧（choices:[]）必须透传到客户端——这是透明转发的验收点",
                resp.body.contains("\"choices\":[]") && resp.body.contains("\"usage\""));
    }

    /**
     * 透明转发：除了按候选改写的 model，请求体其余字段（tool_calls 消息、
     * 未知参数）必须一字不动地到达上游。这是相对 ChatModel 实体中转路线的核心收益。
     */
    @Test
    public void unknownFieldsAndToolMessagesPassThrough() throws Exception {
        Resp resp = post("/v1/chat/completions", "{\"model\":\"auto\",\"messages\":[{\"role\":\"assistant\","
                + "\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
                + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{}\"}}]}],"
                + "\"max_tokens\":7,\"logit_bias\":{\"50256\":-100}}");
        Assert.assertEquals(200, resp.status);
        String upstream = MockUpstream.lastBody();
        Assert.assertTrue("model 要被改写成候选声明的上游模型名: " + upstream,
                upstream.contains("\"model\":\"small-model\""));
        Assert.assertTrue("tool_calls 消息必须原样透传: " + upstream, upstream.contains("tool_calls"));
        Assert.assertTrue("未知字段必须原样透传: " + upstream, upstream.contains("logit_bias"));
    }

    // ------------------------------------------------------------------ HTTP

    private static Resp post(String path, String body) throws IOException {
        return post(path, body, null);
    }

    private static Resp post(String path, String body, String authorization) throws IOException {
        HttpURLConnection conn = open("POST", path);
        conn.setRequestProperty("Content-Type", "application/json");
        if (authorization != null) {
            conn.setRequestProperty("Authorization", authorization);
        }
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

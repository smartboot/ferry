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

/**
 * 上游返回 HTTP 500（而不是连接失败）时必须降级，且错误要能被客户端看见。
 * <p>
 * 这条路径和 {@code GatewayE2ETest} 的"连接被拒"不同：非 200 要等错误体收完
 * （提取 OpenAI 的 {@code error.message}）才裁决降级，最后一条候选失败时
 * 该消息要透传进 502 的响应体，不能只回一句 upstream_unavailable。
 */
public class UpstreamHttpErrorTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int GATEWAY_PORT = 19290;
    private static final int FAILING_PORT = 19291;
    private static final int GOOD_PORT = 19292;

    private static final String CONFIG = ""
            + "services:\n"
            + "  - name: failing\n"
            + "    base-url: http://127.0.0.1:" + FAILING_PORT + "/v1\n"
            + "  - name: good\n"
            + "    base-url: http://127.0.0.1:" + GOOD_PORT + "/v1\n"
            + "model-apis:\n"
            + "  - name: chat\n"
            + "    models:\n"
            + "      - name: auto\n"
            + "        providers:\n"
            + "          - service: failing\n"
            + "            model: bad-model\n"
            + "            weight: 100\n"
            + "          - service: good\n"
            + "            model: ok-model\n"
            + "            weight: 0\n"
            + "      - name: bad-model\n"
            + "        providers:\n"
            + "          - service: failing\n";

    private static HttpServer failing;
    private static HttpServer good;
    private static Ferry ferry;

    @BeforeClass
    public static void setUp() throws Exception {
        failing = MockUpstream.start(FAILING_PORT, "failing", true);
        good = MockUpstream.start(GOOD_PORT, "good", false);
        // 配置装载在容器里（FerryConfigFactory），测试用系统属性指向各自的临时配置文件
        Path config = Files.createTempFile("ferry-upstream-", ".yaml");
        Files.write(config, CONFIG.getBytes(UTF8));
        System.setProperty("ferry.config", config.toString());
        ferry = Ferry.start(GATEWAY_PORT);
    }

    @AfterClass
    public static void tearDown() {
        if (ferry != null) {
            ferry.stop();
        }
        if (failing != null) {
            failing.shutdown();
        }
        if (good != null) {
            good.shutdown();
        }
    }

    @Test
    public void httpErrorFallsBackToNextCandidate() throws Exception {
        Resp resp = post("{\"model\":\"auto\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        Assert.assertEquals("500 必须降级，不能原样回给客户端", 200, resp.status);
        Assert.assertEquals("good", resp.provider);
        Assert.assertTrue(resp.body.contains("\"content\":\"ok\""));
    }

    @Test
    public void lastCandidateErrorIsVisibleToClient() throws Exception {
        Resp resp = post("{\"model\":\"bad-model\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        Assert.assertEquals("没有下一个候选时回 502", 502, resp.status);
        Assert.assertTrue("上游错误信息要透出来，不能只回一句 upstream_unavailable: " + resp.body,
                resp.body.contains("mock upstream failing is down"));
    }

    // ------------------------------------------------------------------ HTTP

    private static Resp post(String body) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + GATEWAY_PORT + "/v1/chat/completions").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        OutputStream out = conn.getOutputStream();
        out.write(body.getBytes(UTF8));
        out.flush();
        out.close();

        Resp resp = new Resp();
        resp.status = conn.getResponseCode();
        InputStream in = resp.status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        resp.body = in == null ? "" : drain(in);
        if (conn.getHeaderField("X-Ferry-Provider") != null) {
            resp.provider = conn.getHeaderField("X-Ferry-Provider");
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
        private String provider;
    }
}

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

/**
 * 首包超时（阿里云 first-token-timeout 语义）：上游连上了但迟迟不给首字节，
 * 到时限就视为本次尝试失败、切换下一个候选——不能让客户端一直挂着。
 * <p>
 * {@code slow} mock 建连后睡 5 秒才回；{@code fast} 立即回。
 * 主选是 slow，300ms 首包超时后必须切到 fast。
 */
public class FirstTokenTimeoutTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int GATEWAY_PORT = 19390;
    private static final int SLOW_PORT = 19391;
    private static final int FAST_PORT = 19392;

    private static final String CONFIG = ""
            + "services:\n"
            + "  - name: slow\n"
            + "    base-url: http://127.0.0.1:" + SLOW_PORT + "/v1\n"
            + "  - name: fast\n"
            + "    base-url: http://127.0.0.1:" + FAST_PORT + "/v1\n"
            + "model-apis:\n"
            + "  - name: chat\n"
            + "    first-token-timeout: 300ms\n"
            + "    models:\n"
            + "      - name: auto\n"
            + "        providers:\n"
            + "          - service: slow\n"
            + "            model: slow-model\n"
            + "            weight: 100\n"
            + "          - service: fast\n"
            + "            model: fast-model\n"
            + "            weight: 0\n";

    private static HttpServer slow;
    private static HttpServer fast;
    private static Ferry ferry;

    @BeforeClass
    public static void setUp() throws Exception {
        slow = MockUpstream.start(SLOW_PORT, "slow", false, 5000);
        fast = MockUpstream.start(FAST_PORT, "fast", false);
        FerryConfig config = ConfigLoader.load(CONFIG);
        ferry = Ferry.start(config, GATEWAY_PORT);
    }

    @AfterClass
    public static void tearDown() {
        if (ferry != null) {
            ferry.stop();
        }
        if (slow != null) {
            slow.shutdown();
        }
        if (fast != null) {
            fast.shutdown();
        }
    }

    @Test
    public void firstTokenTimeoutFailsOverToNextCandidate() throws Exception {
        long start = System.currentTimeMillis();
        HttpURLConnection conn = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + GATEWAY_PORT + "/v1/chat/completions").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(3000);
        // 5s：slow 的迟到响应如果没被丢弃，这个测试会等到它
        conn.setReadTimeout(5000);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        OutputStream out = conn.getOutputStream();
        out.write("{\"model\":\"auto\",\"messages\":[]}".getBytes(UTF8));
        out.flush();
        out.close();

        Assert.assertEquals("首包超时后必须切到 fast", 200, conn.getResponseCode());
        Assert.assertEquals("fast", conn.getHeaderField("X-Ferry-Provider"));
        String body = drain(conn);
        Assert.assertTrue(body.contains("\"model\":\"fast-model\""));
        long elapsed = System.currentTimeMillis() - start;
        Assert.assertTrue("等 5 秒才回说明超时没生效，耗时 " + elapsed + "ms", elapsed < 4000);
        conn.disconnect();
    }

    private static String drain(HttpURLConnection conn) throws IOException {
        InputStream in = conn.getResponseCode() >= 400 ? conn.getErrorStream() : conn.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int read;
        while (in != null && (read = in.read(buf)) > 0) {
            out.write(buf, 0, read);
        }
        if (in != null) {
            in.close();
        }
        return new String(out.toByteArray(), UTF8);
    }
}

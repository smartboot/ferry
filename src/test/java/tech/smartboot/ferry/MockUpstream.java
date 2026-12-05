/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.Feat;
import tech.smartboot.feat.core.common.io.BodyInputStream;
import tech.smartboot.feat.core.server.HttpHandler;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.HttpResponse;
import tech.smartboot.feat.core.server.HttpServer;
import tech.smartboot.feat.core.server.ServerOptions;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

/**
 * 一个假的 OpenAI 兼容上游，只做两件事：把收到的 model 原样回显、按 stream 决定返回 JSON 还是 SSE。
 * <p>
 * 测试断言"请求被路由到了哪个 provider 和哪个模型"，靠的就是回显的 model 与 {@code X-Mock-Provider} 头；
 * 断言"请求体透传"则靠每个 MockUpstream 实例独立保存的 {@link #lastBody}。
 * <p>
 * {@code failStatus > 0} 时直接返回该状态码（用于 408/429/5xx 降级覆盖）；
 * {@code failStatus == 0} 且 {@code fail == true} 时保持旧行为，返回 500。
 * {@code gzipResponse} 为真时返回 gzip 编码的 JSON 响应体（透传路径的验收点：
 * Content-Encoding 头与原始字节必须原样到达客户端）；{@code emptyResponse} 为真时返回
 * 200 + 零长度响应体（零长度专项）。
 */
public final class MockUpstream {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    /**
     * 最近一次收到的请求体原文。测试用它校验网关改写了什么、没改什么。
     */
    private final AtomicReference<String> lastBody = new AtomicReference<String>("");
    private final AtomicReference<String> lastPath = new AtomicReference<String>("");
    private final AtomicReference<String> lastAuth = new AtomicReference<String>("");
    private final AtomicReference<String> lastAnthropicHeaders = new AtomicReference<String>("");
    private final CountDownLatch streamingRequestReceived = new CountDownLatch(1);
    private final CountDownLatch streamingClientDisconnected = new CountDownLatch(1);
    private HttpServer server;
    private boolean gzipResponse;
    private boolean emptyResponse;
    private boolean anthropicResponse;

    private MockUpstream() {
    }

    public String lastBody() {
        return lastBody.get();
    }

    /**
     * 最近一次收到的请求路径。测试用它断言"网关把请求发到了哪个上游端点"。
     */
    public String lastPath() {
        return lastPath.get();
    }

    /**
     * 最近一次收到的 Authorization 头（openai 驱动应该发 Bearer）。
     */
    public String lastAuth() {
        return lastAuth.get();
    }

    /**
     * 最近一次收到的 anthropic 鉴权头（"x-api-key=...,version=..."；anthropic 驱动应该发这两个）。
     */
    public String lastAnthropicHeaders() {
        return lastAnthropicHeaders.get();
    }

    public HttpServer server() {
        return server;
    }

    public boolean awaitStreamingRequest(long timeout, TimeUnit unit) throws InterruptedException {
        return streamingRequestReceived.await(timeout, unit);
    }

    public boolean awaitStreamingClientDisconnect(long timeout, TimeUnit unit) throws InterruptedException {
        return streamingClientDisconnected.await(timeout, unit);
    }

    public static MockUpstream start(final int port, final String name, final boolean fail) {
        return start(port, name, fail, 0);
    }

    /**
     * @param failStatus 大于 0 时优先于 {@code fail}，直接返回该 HTTP 状态码
     */
    public static MockUpstream start(final int port, final String name, final boolean fail, final int failStatus) {
        return start(port, name, fail, failStatus, false, false);
    }

    /**
     * gzip 响应体专项：200 + Content-Encoding: gzip + 压缩后的 JSON。
     */
    public static MockUpstream startGzip(final int port, final String name) {
        return start(port, name, false, 0, true, false);
    }

    /**
     * 零长度响应体专项：200 + Content-Length: 0。
     */
    public static MockUpstream startEmptyBody(final int port, final String name) {
        return start(port, name, false, 0, false, true, false);
    }

    /**
     * Anthropic Messages 形态的上游：非流式返回 message JSON（content blocks + usage），
     * 流式返回 message_start → content_block_delta* → message_delta → message_stop 事件。
     */
    public static MockUpstream startAnthropic(final int port, final String name) {
        return start(port, name, false, 0, false, false, true);
    }

    private static MockUpstream start(final int port, final String name, final boolean fail) {
        return start(port, name, fail, 0, false, false, false);
    }

    /**
     * @param failStatus 大于 0 时优先于 {@code fail}，直接返回该 HTTP 状态码
     */
    public static MockUpstream start(final int port, final String name, final boolean fail, final int failStatus) {
        return start(port, name, fail, failStatus, false, false, false);
    }

    private static MockUpstream start(final int port, final String name, final boolean fail,
                                      final int failStatus, final boolean gzip, final boolean empty,
                                      final boolean anthropic) {
        final MockUpstream mock = new MockUpstream();
        mock.gzipResponse = gzip;
        mock.emptyResponse = empty;
        mock.anthropicResponse = anthropic;
        ServerOptions options = new ServerOptions();
        options.setIdleTimeout(60000);
        mock.server = Feat.httpServer(options).httpHandler(new HttpHandler() {
            @Override
            public void handle(HttpRequest request) {
                handle(request, new CompletableFuture<Void>());
            }

            @Override
            public void handle(HttpRequest request, CompletableFuture<Void> future) {
                try {
                    byte[] raw = readBody(request);
                    String body = new String(raw, UTF8);
                    mock.lastBody.set(body);
                    mock.lastPath.set(request.getRequestURI());
                    mock.lastAuth.set(nullToEmpty(request.getHeader("Authorization")));
                    mock.lastAnthropicHeaders.set("x-api-key=" + nullToEmpty(request.getHeader("x-api-key"))
                            + ",version=" + nullToEmpty(request.getHeader("anthropic-version")));
                    JSONObject payload = JSON.parseObject(body);
                    int status = failStatus > 0 ? failStatus : (fail ? 500 : 0);
                    if (status > 0) {
                        writeJson(request, status,
                                "{\"error\":{\"message\":\"mock upstream " + name + " returned " + status + "\"}}",
                                name);
                        return;
                    }
                    if (mock.emptyResponse) {
                        writeEmpty(request, name);
                        return;
                    }
                    String model = payload == null ? "" : payload.getString("model");
                    boolean stream = payload != null && Boolean.TRUE.equals(payload.getBoolean("stream"));
                    String path = request.getRequestURI();
                    if (mock.anthropicResponse) {
                        if (stream) {
                            writeAnthropicSse(request, model);
                        } else {
                            writeJson(request, 200, anthropicMessage(model), name);
                        }
                    } else if (mock.gzipResponse) {
                        writeGzip(request, model, name);
                    } else if (path.endsWith("/embeddings")) {
                        writeJson(request, 200, embedding(model), name);
                    } else if (path.endsWith("/completions") && !path.endsWith("/chat/completions")) {
                        writeJson(request, 200, textCompletion(model), name);
                    } else if (stream && Boolean.TRUE.equals(payload.getBoolean("simulate_disconnect"))) {
                        writeSseUntilDisconnected(request, model, mock);
                    } else if (stream && Boolean.TRUE.equals(payload.getBoolean("simulate_upstream_interrupt"))) {
                        writeInterruptedSse(request, model);
                    } else if (stream) {
                        writeSse(request, model);
                    } else {
                        writeJson(request, 200, completion(model), name);
                    }
                } catch (Throwable t) {
                    writeJson(request, 500, "{\"error\":{\"message\":\"" + t + "\"}}", name);
                } finally {
                    future.complete(null);
                }
            }
        });
        mock.server.listen(port);
        return mock;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String anthropicMessage(String model) {
        return "{\"id\":\"msg-mock\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"" + model + "\","
                + "\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],"
                + "\"stop_reason\":\"end_turn\",\"stop_sequence\":null,"
                + "\"usage\":{\"input_tokens\":3,\"output_tokens\":5}}";
    }

    /**
     * 标准 Anthropic SSE 序列：message_start → content_block_start → 3×content_block_delta →
     * content_block_stop → message_delta（stop_reason + usage）→ message_stop。
     */
    private static void writeAnthropicSse(HttpRequest request, String model) {
        HttpResponse response = request.getResponse();
        try {
            response.setHttpStatus(200, "OK");
            response.setHeader("Content-Type", "text/event-stream;charset=utf-8");
            response.setHeader("Cache-Control", "no-cache");
            response.write(("event: message_start\n"
                    + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg-mock\",\"type\":\"message\","
                    + "\"role\":\"assistant\",\"model\":\"" + model + "\",\"content\":[],\"stop_reason\":null,"
                    + "\"usage\":{\"input_tokens\":3,\"output_tokens\":1}}}\n\n").getBytes(UTF8));
            response.write(("event: content_block_start\n"
                    + "data: {\"type\":\"content_block_start\",\"index\":0,"
                    + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n").getBytes(UTF8));
            for (int i = 0; i < 3; i++) {
                response.write(("event: content_block_delta\n"
                        + "data: {\"type\":\"content_block_delta\",\"index\":0,"
                        + "\"delta\":{\"type\":\"text_delta\",\"text\":\"part" + i + "\"}}\n\n").getBytes(UTF8));
            }
            response.write(("event: content_block_stop\n"
                    + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n").getBytes(UTF8));
            response.write(("event: message_delta\n"
                    + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\","
                    + "\"stop_sequence\":null},\"usage\":{\"output_tokens\":5}}\n\n").getBytes(UTF8));
            response.write(("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n").getBytes(UTF8));
            response.getOutputStream().flush();
        } catch (IOException ignored) {
            // 客户端提前断开时忽略
        } finally {
            response.close();
        }
    }

    private static void writeEmpty(HttpRequest request, String name) {
        HttpResponse response = request.getResponse();
        try {
            response.setHttpStatus(200, "OK");
            response.setHeader("Content-Type", "application/json;charset=utf-8");
            response.setHeader("Content-Length", "0");
            response.setHeader("X-Mock-Provider", name);
        } catch (Throwable ignored) {
            // 测试里不关心写失败
        } finally {
            response.close();
        }
    }

    private static void writeGzip(HttpRequest request, String model, String name) {
        HttpResponse response = request.getResponse();
        try {
            ByteArrayOutputStream compressed = new ByteArrayOutputStream();
            GZIPOutputStream gzip = new GZIPOutputStream(compressed);
            gzip.write(completion(model).getBytes(UTF8));
            gzip.close();
            byte[] bytes = compressed.toByteArray();
            response.setHttpStatus(200, "OK");
            response.setHeader("Content-Type", "application/json;charset=utf-8");
            response.setHeader("Content-Encoding", "gzip");
            response.setHeader("Content-Length", String.valueOf(bytes.length));
            response.setHeader("X-Mock-Provider", name);
            response.write(bytes);
        } catch (IOException ignored) {
            // 测试里不关心写失败
        } finally {
            response.close();
        }
    }

    private static String completion(String model) {
        return "{\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion\",\"created\":1,"
                + "\"model\":\"" + model + "\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                + "\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":5,\"total_tokens\":8}}";
    }

    private static String textCompletion(String model) {
        return "{\"id\":\"cmpl-mock\",\"object\":\"text_completion\",\"created\":1,"
                + "\"model\":\"" + model + "\","
                + "\"choices\":[{\"text\":\"ok\",\"index\":0,\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":5,\"total_tokens\":8}}";
    }

    private static String embedding(String model) {
        return "{\"object\":\"list\",\"model\":\"" + model + "\","
                + "\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":[0.1,0.2,0.3]}],"
                + "\"usage\":{\"prompt_tokens\":3,\"total_tokens\":3}}";
    }

    private static void writeJson(HttpRequest request, int status, String body, String name) {
        HttpResponse response = request.getResponse();
        try {
            byte[] bytes = body.getBytes(UTF8);
            String reason = status == 200 ? "OK"
                    : status == 408 ? "Request Timeout"
                    : status == 429 ? "Too Many Requests"
                    : status >= 500 ? "Internal Server Error"
                    : "Error";
            response.setHttpStatus(status, reason);
            response.setHeader("Content-Type", "application/json;charset=utf-8");
            response.setHeader("Content-Length", String.valueOf(bytes.length));
            response.setHeader("X-Mock-Provider", name);
            response.write(bytes);
        } catch (IOException ignored) {
            // 测试里不关心写失败
        } finally {
            response.close();
        }
    }

    /**
     * 三个 content chunk + 一个 {@code choices:[]} 的 usage 帧 + [DONE]。
     * 帧格式与 OpenAI 完全一致，usage 帧是网关透传路径的验收点：必须原样到达客户端。
     */
    private static void writeSse(HttpRequest request, String model) {
        HttpResponse response = request.getResponse();
        try {
            response.setHttpStatus(200, "OK");
            response.setHeader("Content-Type", "text/event-stream;charset=utf-8");
            response.setHeader("Cache-Control", "no-cache");
            response.setHeader("X-Mock-Provider", "mock");
            for (int i = 0; i < 3; i++) {
                String chunk = "{\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion.chunk\",\"model\":\"" + model
                        + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"part" + i + "\"}}]}";
                response.write(("data: " + chunk + "\n\n").getBytes(UTF8));
                response.getOutputStream().flush();
            }
            String usage = "{\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion.chunk\",\"model\":\"" + model
                    + "\",\"choices\":[],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":5,\"total_tokens\":8}}";
            response.write(("data: " + usage + "\n\n").getBytes(UTF8));
            response.write("data: [DONE]\n\n".getBytes(UTF8));
            response.getOutputStream().flush();
        } catch (IOException ignored) {
            // 客户端提前断开时忽略
        } finally {
            response.close();
        }
    }

    private static void writeInterruptedSse(HttpRequest request, String model) {
        HttpResponse response = request.getResponse();
        try {
            response.setHttpStatus(200, "OK");
            response.setHeader("Content-Type", "text/event-stream;charset=utf-8");
            response.setHeader("Cache-Control", "no-cache");
            String chunk = "{\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion.chunk\",\"model\":\""
                    + model + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"partial\"}}]}";
            response.write(("data: " + chunk + "\n\n").getBytes(UTF8));
            response.getOutputStream().flush();
        } catch (IOException ignored) {
            // The test is concerned with the truncated upstream stream.
        } finally {
            response.close();
        }
    }

    private static void writeSseUntilDisconnected(HttpRequest request, String model, MockUpstream mock) {
        mock.streamingRequestReceived.countDown();
        HttpResponse response = request.getResponse();
        try {
            response.setHttpStatus(200, "OK");
            response.setHeader("Content-Type", "text/event-stream;charset=utf-8");
            response.setHeader("Cache-Control", "no-cache");
            for (int i = 0; i < 10000; i++) {
                String chunk = "{\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion.chunk\",\"model\":\""
                        + model + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"part" + i
                        + "\"}}]}";
                response.write(("data: " + chunk + "\n\n").getBytes(UTF8));
                response.getOutputStream().flush();
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } catch (IOException e) {
            mock.streamingClientDisconnected.countDown();
        } finally {
            response.close();
        }
    }

    private static byte[] readBody(HttpRequest request) throws IOException {
        long length = request.getContentLength();
        BodyInputStream in = request.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream(length > 0 ? (int) length : 256);
        byte[] buf = new byte[1024];
        int total = 0;
        int read;
        while ((read = in.read(buf)) > 0) {
            out.write(buf, 0, read);
            total += read;
            if (length > 0 && total >= length) {
                break;
            }
        }
        return out.toByteArray();
    }
}

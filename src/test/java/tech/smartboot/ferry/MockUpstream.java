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

/**
 * 一个假的 OpenAI 兼容上游，只做两件事：把收到的 model 原样回显、按 stream 决定返回 JSON 还是 SSE。
 * <p>
 * 测试断言"请求被路由到了哪个 provider 和哪个模型"，靠的就是回显的 model 与 {@code X-Mock-Provider} 头。
 */
final class MockUpstream {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /**
     * 最近一次收到的请求里有没有 {@code stream_options.include_usage}。
     * 网关必须主动注入它，否则流式响应不会带 usage，计量只能靠估算。
     */
    static volatile boolean lastUsageInjected;

    private MockUpstream() {
    }

    static HttpServer start(final int port, final String name, final boolean fail) {
        ServerOptions options = new ServerOptions();
        options.setIdleTimeout(60000);
        HttpServer server = Feat.httpServer(options).httpHandler(new HttpHandler() {
            @Override
            public void handle(HttpRequest request) {
                handle(request, new CompletableFuture<Void>());
            }

            @Override
            public void handle(HttpRequest request, CompletableFuture<Void> future) {
                try {
                    JSONObject payload = JSON.parseObject(new String(readBody(request), UTF8));
                    if (fail) {
                        writeJson(request, 500, "{\"error\":{\"message\":\"mock upstream " + name + " is down\"}}",
                                name, false);
                        return;
                    }
                    String model = payload == null ? "" : payload.getString("model");
                    boolean stream = payload != null && Boolean.TRUE.equals(payload.getBoolean("stream"));
                    boolean usageInjected = payload != null && payload.getJSONObject("stream_options") != null
                            && Boolean.TRUE.equals(payload.getJSONObject("stream_options").getBoolean("include_usage"));
                    lastUsageInjected = usageInjected;
                    if (stream) {
                        writeSse(request, model, usageInjected);
                    } else {
                        writeJson(request, 200, completion(model), name, usageInjected);
                    }
                } catch (Throwable t) {
                    writeJson(request, 500, "{\"error\":{\"message\":\"" + t + "\"}}", name, false);
                } finally {
                    future.complete(null);
                }
            }
        });
        server.listen(port);
        return server;
    }

    private static String completion(String model) {
        return "{\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion\",\"created\":1,"
                + "\"model\":\"" + model + "\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                + "\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":5,\"total_tokens\":8}}";
    }

    private static void writeJson(HttpRequest request, int status, String body, String name, boolean usageInjected) {
        HttpResponse response = request.getResponse();
        try {
            byte[] bytes = body.getBytes(UTF8);
            response.setHttpStatus(status, status == 200 ? "OK" : "Internal Server Error");
            response.setHeader("Content-Type", "application/json;charset=utf-8");
            response.setHeader("Content-Length", String.valueOf(bytes.length));
            response.setHeader("X-Mock-Provider", name);
            response.setHeader("X-Mock-Usage-Injected", String.valueOf(usageInjected));
            response.write(bytes);
        } catch (IOException ignored) {
            // 测试里不关心写失败
        } finally {
            response.close();
        }
    }

    /**
     * 三个 chunk + [DONE]。帧格式与 OpenAI 完全一致，网关只要透传就能被 SDK 解析。
     */
    private static void writeSse(HttpRequest request, String model, boolean usageInjected) {
        HttpResponse response = request.getResponse();
        try {
            response.setHttpStatus(200, "OK");
            response.setHeader("Content-Type", "text/event-stream;charset=utf-8");
            response.setHeader("Cache-Control", "no-cache");
            response.setHeader("X-Mock-Provider", "mock");
            response.setHeader("X-Mock-Usage-Injected", String.valueOf(usageInjected));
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

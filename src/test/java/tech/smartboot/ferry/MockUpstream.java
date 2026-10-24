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

    private MockUpstream() {
    }

    static HttpServer start(final int port, final String name, final boolean fail) {
        return start(port, name, fail, 0);
    }

    /**
     * @param delayMs 响应前先睡这么久：模拟"连上了但首包很慢"的上游，测首包超时降级
     */
    static HttpServer start(final int port, final String name, final boolean fail, final long delayMs) {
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
                    if (delayMs > 0) {
                        Thread.sleep(delayMs);
                    }
                    JSONObject payload = JSON.parseObject(new String(readBody(request), UTF8));
                    if (fail) {
                        writeJson(request, 500, "{\"error\":{\"message\":\"mock upstream " + name + " is down\"}}",
                                name);
                        return;
                    }
                    String model = payload == null ? "" : payload.getString("model");
                    boolean stream = payload != null && Boolean.TRUE.equals(payload.getBoolean("stream"));
                    if (stream) {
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

    private static void writeJson(HttpRequest request, int status, String body, String name) {
        HttpResponse response = request.getResponse();
        try {
            byte[] bytes = body.getBytes(UTF8);
            response.setHttpStatus(status, status == 200 ? "OK" : "Internal Server Error");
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
     * 帧格式与 OpenAI 完全一致，网关要能在 feat-ai 丢掉 usage 帧之后照常收尾。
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

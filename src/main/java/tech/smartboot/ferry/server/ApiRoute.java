/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.server;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.AsyncBodyReadUpgrade;
import tech.smartboot.feat.core.common.io.BodyInputStream;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.core.config.ModelApiConfig;
import tech.smartboot.ferry.core.route.ModelRouter;
import tech.smartboot.ferry.core.route.RouteDecision;
import tech.smartboot.ferry.server.proxy.ChatProxy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.concurrent.CompletableFuture;

/**
 * 一个模型 API 内的路由逻辑：端点分发 + 模型匹配，选好候选链后交给
 * {@link ChatProxy}（纯转发引擎）。
 * <p>
 * 一个模型 API 一个实例，挂在 {@link ChatRoute} 的内部路由表上——
 * 路由变更时随 Router 一起重建。职责边界：这里决定"打到哪"，{@code ChatProxy}
 * 决定"怎么转发、失败了怎么办"。
 */
final class ApiRoute implements RouterHandler {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    /** openai 协议的默认路由（挂在 base-path 之后） */
    private static final String EP_CHAT = "/v1/chat/completions";
    private static final String EP_COMPLETIONS = "/v1/completions";
    private static final String EP_EMBEDDINGS = "/v1/embeddings";
    private static final String EP_MODELS = "/v1/models";
    /**
     * 超过这个大小不做异步缓冲，交给下游读体逻辑报 413。
     */
    private static final int MAX_ASYNC_BODY = 16 * 1024 * 1024;
    /**
     * 请求体大小上限。以前是 ferry.yaml 的 server.max-body-size，
     * server 段归 feat.yaml 后不再可配；需要可配时应在 feat.yaml 支持 long 字段。
     */
    private static final int MAX_BODY_SIZE = 8 * 1024 * 1024;

    private final ModelRouter modelRouter;
    private final ChatProxy proxy;
    private final ModelApiConfig api;

    ApiRoute(ModelRouter modelRouter, ChatProxy proxy, ModelApiConfig api) {
        this.modelRouter = modelRouter;
        this.proxy = proxy;
        this.api = api;
    }

    /**
     * 请求头到达时就把 body 切成"异步攒包"模式。
     * <p>
     * 不做这一步，读 body 就是一次真实的 socket 读，会占住网络线程；
     * 做了之后读 body 变成从内存缓冲区读，耗时与 body 大小相关而与网络无关。
     * 只有带 Content-Length 的请求能这么干，chunked 只能退回同步读。
     */
    @Override
    public void onHeaderComplete(HttpEndpoint request) throws IOException {
        long contentLength = request.getContentLength();
        if (contentLength > 0 && contentLength <= MAX_ASYNC_BODY && request.getUpgrade() == null) {
            request.setUpgrade(new AsyncBodyReadUpgrade(request, (int) contentLength));
        }
    }

    @Override
    public void handle(Context ctx) throws Throwable {
        handle(ctx, new CompletableFuture<Void>());
    }

    @Override
    public void handle(Context ctx, CompletableFuture<Void> future) throws Throwable {
        HttpRequest request = ctx.Request;
        String endpoint = endpointOf(request);

        // 端点分发：models 列表 / chat 主链路 / 已规划未实现的端点
        if (EP_MODELS.equals(endpoint)) {
            if (!"GET".equalsIgnoreCase(request.getMethod())) {
                Responder.error(request, 405, "method not allowed: " + request.getMethod(),
                        "invalid_request_error", "method_not_allowed");
            } else {
                Responder.json(request, 200, api.modelsJson());
            }
            future.complete(null);
            return;
        }
        if (!EP_CHAT.equals(endpoint) && !EP_COMPLETIONS.equals(endpoint) && !EP_EMBEDDINGS.equals(endpoint)) {
            Responder.error(request, 404, "unknown endpoint: " + endpoint,
                    "invalid_request_error", "unknown_endpoint");
            future.complete(null);
            return;
        }
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            Responder.error(request, 405, "method not allowed: " + request.getMethod(),
                    "invalid_request_error", "method_not_allowed");
            future.complete(null);
            return;
        }
        if (!EP_CHAT.equals(endpoint)) {
            // 已规划但 M1 不做的端点回 501，不该被当成 JSON 解析失败回 400
            Responder.error(request, 501, "端点尚未实现: " + endpoint,
                    "invalid_request_error", "not_implemented");
            future.complete(null);
            return;
        }

        // 请求体解析
        JSONObject payload;
        try {
            byte[] raw = readBody(request);
            payload = JSON.parseObject(new String(raw, UTF8));
            if (payload == null) {
                throw new IllegalArgumentException("请求体不是合法的 JSON 对象");
            }
        } catch (IllegalArgumentException e) {
            Responder.error(request, 400, e.getMessage(), "invalid_request_error", "invalid_json");
            future.complete(null);
            return;
        } catch (IOException e) {
            Responder.error(request, 400, "读取请求体失败: " + e.getMessage(),
                    "invalid_request_error", "body_read_error");
            future.complete(null);
            return;
        }

        String model = payload.getString("model");
        if (model == null || model.isEmpty()) {
            Responder.error(request, 400, "缺少 model 字段", "invalid_request_error", "missing_model");
            future.complete(null);
            return;
        }

        // 模型匹配：model 与该入口的模型条目精确匹配，展开候选链后交给转发引擎
        RouteDecision decision = modelRouter.decide(api, model);
        if (decision.isEmpty()) {
            Responder.error(request, 404,
                    "模型未配置: " + model + "（该入口下可用: " + api.exposedModels() + "）",
                    "invalid_request_error", "model_not_found");
            future.complete(null);
            return;
        }

        proxy.forward(request, future, api, decision, payload);
    }

    /**
     * 请求路径去掉 base-path 后的端点路径。路由表只注册了协议默认路由，
     * 正常不会走到不认识的端点，这里的 null 分支只是防御。
     */
    private String endpointOf(HttpRequest request) {
        String endpoint = api.strip(request.getRequestURI());
        return endpoint != null && endpoint.startsWith("/") ? endpoint : request.getRequestURI();
    }

    private static byte[] readBody(HttpRequest request) throws IOException {
        int max = MAX_BODY_SIZE;
        long contentLength = request.getContentLength();
        BodyInputStream in = request.getInputStream();
        if (contentLength > max) {
            throw new IllegalArgumentException("请求体过大: " + contentLength + " bytes，上限 " + max);
        }
        if (contentLength > 0) {
            byte[] buf = new byte[(int) contentLength];
            int offset = 0;
            while (offset < buf.length) {
                int read = in.read(buf, offset, buf.length - offset);
                if (read < 0) {
                    break;
                }
                offset += read;
            }
            if (offset == buf.length) {
                return buf;
            }
            byte[] smaller = new byte[offset];
            System.arraycopy(buf, 0, smaller, 0, offset);
            return smaller;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        byte[] buf = new byte[4096];
        int read;
        while ((read = in.read(buf)) > 0) {
            out.write(buf, 0, read);
            if (out.size() > max) {
                throw new IllegalArgumentException("请求体过大");
            }
        }
        return out.toByteArray();
    }
}

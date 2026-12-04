/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.AsyncBodyReadUpgrade;
import tech.smartboot.feat.core.common.io.BodyInputStream;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.controller.forward.Forwarder;
import tech.smartboot.ferry.core.config.ModelApiConfig;
import tech.smartboot.ferry.core.config.RouteStrategy;
import tech.smartboot.ferry.core.route.ModelRouter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 一个模型 API 内的协议入口：鉴权、端点分发和请求体解析；模型路由交给
 * {@link ModelRouter}，执行与上游转发交给 {@link Forwarder}。
 * <p>
 * 一个模型 API 一个实例，挂在 {@link GatewayController} 的内部路由表上——
 * 路由变更时随 Router 一起重建。职责边界：{@link ModelRouter} 决定"打到哪"，
 * {@code Forwarder} 决定"怎么转发、失败了怎么办"。时序上分两段：{@code onHeaderComplete} 在头阶段
 * 裁决鉴权与端点/方法（非法请求直接拒，body 都不收）；{@code handle} 只做
 * body 解析、模型匹配与转发。
 * <p>
 * 模型匹配由 {@link ModelRouter} 完成，先匹配模型，再展开候选并排序：
 * <ol>
 *   <li><b>解析模型条目</b>：{@code model} 与 {@code models[].name} 精确匹配；
 *       没有声明的名字回 404，不静默改路——客户端写错模型名比 404 难查得多；</li>
 *   <li><b>展开变体池</b>：每个变体（服务 × 上游模型名 × 权重）都是一个候选；</li>
 *   <li><b>按权重选主、按权重排降级序</b>，再把模型 API 的 {@code fallback}
 *       逐条解析并按配置顺序追加到链尾。</li>
 * </ol>
 * {@link ModelRouter#plan(String)} 只读模型 API 配置并返回不可变候选列表。
 * 按观测指标选优（latency-first）属 M2。
 */
final class ModelApiHandler implements RouterHandler {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    /**
     * openai 协议的默认路由（挂在 base-path 之后）
     */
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

    private final Forwarder forwarder;
    private final ModelApiConfig api;
    private final ModelRouter modelRouter;

    ModelApiHandler(Forwarder forwarder, ModelApiConfig api) {
        this.forwarder = forwarder;
        this.api = api;
        this.modelRouter = new ModelRouter(api);
    }

    /**
     * 请求头到齐即裁决一切"只看头"的逻辑：消费者 apiKey 鉴权、端点分发、方法检查。
     * <p>
     * 在这里写响应并 close 的话，框架检测到响应已关闭就不会继续读 body、也不会再回调
     * {@code handle}（feat 自带 BasicAuthServerHandler 同款机制）——非法请求连 body
     * 都不收，直接 401/404/405 掉头。通过全部校验的请求才切"异步攒包"模式，
     * {@code handle} 里只剩解析 body、转发 provider 的逻辑。
     */
    @Override
    public void onHeaderComplete(HttpEndpoint request) throws IOException {
        if (!authorized(request) || !precheck(request)) {
            return;
        }
        // 通过校验的 chat 请求才需要攒 body：切成"异步攒包"模式后读 body 是从内存
        // 缓冲区读（不占网络线程）；不带 Content-Length / chunked / 超大的退回同步读
        long contentLength = request.getContentLength();
        if (contentLength > 0 && contentLength <= MAX_ASYNC_BODY && request.getUpgrade() == null) {
            request.setUpgrade(new AsyncBodyReadUpgrade(request, (int) contentLength));
        }
    }

    /**
     * 消费者 apiKey 鉴权。入口没配 {@code api-keys} 时放行（M1 默认不鉴权）；
     * 配了则要求 {@code Authorization: Bearer <key>}（裸 key 也认），命中任一配置 key 才放行。
     * 比较用常量时间，避免靠响应时延逐字节猜 key。
     *
     * @return true = 放行；false = 已写 401 响应并关闭连接
     */
    private boolean authorized(HttpRequest request) {
        if (!api.authEnabled()) {
            return true;
        }
        String token = bearer(request.getHeader("Authorization"));
        byte[] supplied = token.getBytes(UTF8);
        for (String key : api.apiKeys()) {
            if (MessageDigest.isEqual(key.getBytes(UTF8), supplied)) {
                return true;
            }
        }
        Responder.error(request, 401, "invalid api key", "invalid_request_error", "invalid_api_key");
        return false;
    }

    /**
     * 从 {@code Authorization} 头里取调用凭证：剥掉 {@code Bearer } 前缀（大小写不敏感），
     * 没有前缀就当裸 key 处理。缺头返回空串（必然比对失败）。
     */
    private static String bearer(String authorization) {
        if (authorization == null) {
            return "";
        }
        String v = authorization.trim();
        if (v.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return v.substring(7).trim();
        }
        return v;
    }

    /**
     * 只依赖请求头的端点与方法分发：models 列表直接回、打错的端点回 404、
     * 错误的方法回 405、已规划未实现的端点回 501。命中即写响应并 close。
     *
     * @return true = 是合法的 chat 请求，等 body 到齐后回调 {@code handle}
     */
    private boolean precheck(HttpRequest request) {
        String endpoint = endpointOf(request);
        if (EP_MODELS.equals(endpoint)) {
            if (!"GET".equalsIgnoreCase(request.getMethod())) {
                Responder.error(request, 405, "method not allowed: " + request.getMethod(), "invalid_request_error", "method_not_allowed");
            } else {
                Responder.json(request, 200, api.modelsJson());
            }
            return false;
        }
        if (!EP_CHAT.equals(endpoint) && !EP_COMPLETIONS.equals(endpoint) && !EP_EMBEDDINGS.equals(endpoint)) {
            Responder.error(request, 404, "unknown endpoint: " + endpoint, "invalid_request_error", "unknown_endpoint");
            return false;
        }
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            Responder.error(request, 405, "method not allowed: " + request.getMethod(), "invalid_request_error", "method_not_allowed");
            return false;
        }
        if (!EP_CHAT.equals(endpoint)) {
            // 已规划但 M1 不做的端点回 501，不该被当成 JSON 解析失败回 400
            Responder.error(request, 501, "端点尚未实现: " + endpoint, "invalid_request_error", "not_implemented");
            return false;
        }
        String contentType = request.getHeader("Content-Type");
        if (contentType == null || !contentType.toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) {
            Responder.error(request, 415, "Content-Type must be application/json", "invalid_request_error", "unsupported_media_type");
            return false;
        }
        return true;
    }

    @Override
    public void handle(Context ctx) {
        throw new UnsupportedOperationException();
    }

    /**
     * 连接断开 = 客户端不要这个回答了。转发给 {@code Forwarder} 取消上游请求，
     * 不让上游把没人要的生成继续跑完（"断连即取消"的钩子，此前只有
     * {@code onClose} 分发链路、没人接）。
     */
    @Override
    public void onClose(HttpEndpoint request) {
        forwarder.onConnectionClosed(request);
    }

    /**
     * 走到这里的前提：{@code onHeaderComplete} 已通过鉴权与端点/方法校验。
     * 这里只剩"读 body -> 解析 -> 模型匹配 -> 交给转发引擎"。
     */
    @Override
    public void handle(Context ctx, CompletableFuture<Void> future) throws Throwable {
        HttpRequest request = ctx.Request;

        // 请求体解析
        JSONObject payload;
        try {
            byte[] raw = readBody(request);
            payload = JSON.parseObject(new String(raw, UTF8));
            if (payload == null) {
                throw new IllegalArgumentException("请求体不是合法的 JSON 对象");
            }
        } catch (PayloadTooLargeException e) {
            Responder.error(request, 413, e.getMessage(), "invalid_request_error", "request_too_large");
            future.complete(null);
            return;
        } catch (RuntimeException e) {
            Responder.error(request, 400, e.getMessage(), "invalid_request_error", "invalid_json");
            future.complete(null);
            return;
        } catch (IOException e) {
            Responder.error(request, 400, "读取请求体失败: " + e.getMessage(), "invalid_request_error", "body_read_error");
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
        List<RouteStrategy> candidates = modelRouter.plan(model);
        if (candidates.isEmpty()) {
            Responder.error(request, 404, "模型未配置: " + model + "（该入口下可用: " + api.exposedModels() + "）", "invalid_request_error", "model_not_found");
            future.complete(null);
            return;
        }

        forwarder.forward(request, future, candidates, payload);
    }

    /**
     * 请求路径去掉 base-path 后的端点路径。路由表只注册了协议默认路由，
     * 正常不会走到不认识的端点，这里的 null 分支只是防御。
     */
    private String endpointOf(HttpRequest request) {
        String endpoint = api.strip(request.getRequestURI());
        return endpoint != null && endpoint.startsWith("/") ? endpoint : request.getRequestURI();
    }

    private static final class PayloadTooLargeException extends IllegalArgumentException {
        private PayloadTooLargeException(String message) {
            super(message);
        }
    }

    private static byte[] readBody(HttpRequest request) throws IOException {
        int max = MAX_BODY_SIZE;
        long contentLength = request.getContentLength();
        BodyInputStream in = request.getInputStream();
        if (contentLength > max) {
            throw new PayloadTooLargeException("请求体过大: " + contentLength + " bytes，上限 " + max);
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
                throw new PayloadTooLargeException("请求体过大，上限 " + max + " bytes");
            }
        }
        return out.toByteArray();
    }
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.server.proxy;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.smartboot.socket.transport.AioSession;
import tech.smartboot.feat.ai.chat.entity.Message;
import tech.smartboot.feat.ai.chat.provider.Provider;
import tech.smartboot.feat.core.client.HttpRest;
import tech.smartboot.feat.core.client.stream.Stream;
import tech.smartboot.feat.core.common.io.BodyInputStream;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.HttpResponse;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.ferry.core.config.ConfigStore;
import tech.smartboot.ferry.core.route.Candidate;
import tech.smartboot.ferry.core.route.LatencyStats;
import tech.smartboot.ferry.core.route.ModelRouter;
import tech.smartboot.ferry.core.route.RouteDecision;
import tech.smartboot.ferry.provider.ProviderFactory;
import tech.smartboot.ferry.server.Responder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 数据面的转发核心：解析 -> 选路 -> feat-ai 建请求 -> 逐帧透传 -> 失败降级。
 * <p>
 * M1 只做这一条主链路。鉴权、配额、缓存、内容安全、审计全部留空
 * （它们在 docs/06 里，接进来只需要在 {@link #handle} 前面加一段 Filter 链，不影响这里）。
 * <p>
 * 上游调用**走 feat-ai**：{@code ProviderFactory} 把 provider 配置翻成
 * {@link tech.smartboot.feat.ai.chat.ChatOptions}，{@code Provider#createRequest} 负责 URL、鉴权与协议形态。
 * Ferry 不自己拼上游 HTTP。
 * <p>
 * 这里刻意停在 feat-ai 的<b>适配层</b>（{@code Provider}），没有上到 {@code FeatAI.chatModel}：
 * 后者是给"要读懂响应"的应用用的，它把字节流封成了 {@code ChatStreamListener} 的文本增量，
 * 且 {@code ChatModel.options} 无 getter、{@code ChatOptions#getProvider()} 包级私有，
 * 选了它就拿不回 {@code HttpRest}。网关要的是搬运而非理解，见 docs/03 §3.7，
 * 断言在 {@code FeatAiBoundaryTest}。
 * <p>
 * 两条与 feat-ai 的分工，写在这里免得后来人改错：
 * <ul>
 *   <li><b>请求体整包透传</b>：消息体与厂商扩展参数（tools / temperature / response_format ...）通过
 *       {@code ChatOptions.extraBody} 原样写回。feat-ai 的 {@code Message} 实体只覆盖文本与图片，
 *       拿它反序列化会丢掉 {@code tool_calls}、{@code tool_call_id}、多模态 content parts——
 *       网关"静默丢字段"比"透传错"难查得多（docs/03 §3.5）。</li>
 *   <li><b>响应按字节透传</b>：不走 {@code Provider#parseStreamResponse}，因为它只暴露文本增量，
 *       {@code finish_reason} / {@code usage} / {@code tool_calls} 增量在解析时被丢掉（docs/03 §3.4）。</li>
 * </ul>
 * <p>
 * 四条不能妥协的约束：
 * <ol>
 *   <li>上游每个 chunk 立刻写给客户端并 flush，绝不聚合成完整响应；</li>
 *   <li>调用方断开时立刻取消上游，否则一个没人接收的长回答会继续烧 token；</li>
 *   <li>只有在"还没向客户端提交响应头"时才能降级换上游（docs/05 §5.4）；</li>
 *   <li>每条终止路径都必须 {@code complete} 掉 future，否则连接永远挂着。</li>
 * </ol>
 */
public final class ChatProxy {
    private static final Logger LOGGER = LoggerFactory.getLogger(ChatProxy.class);
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String PATH_CHAT = "/v1/chat/completions";
    private static final String PATH_COMPLETIONS = "/v1/completions";
    private static final String PATH_EMBEDDINGS = "/v1/embeddings";

    /**
     * 上游错误体最多缓存这么多：够判断原因，又不至于把网关内存吃掉。
     */
    private static final int MAX_ERROR_BODY = 64 * 1024;

    private final ConfigStore store;
    private final ModelRouter router;
    private final LatencyStats latency;

    /**
     * 连接 -> 在途请求。feat 在连接关闭时回调 {@code onClose}，
     * 靠这张表把"客户端跑了"翻译成"取消上游"。
     */
    private final Map<HttpEndpoint, Ctx> inflight = new ConcurrentHashMap<HttpEndpoint, Ctx>();

    public ChatProxy(ConfigStore store, ModelRouter router, LatencyStats latency) {
        this.store = store;
        this.router = router;
        this.latency = latency;
    }

    public void handle(HttpRequest request, CompletableFuture<Void> future) {
        String path = request.getRequestURI();
        if (!PATH_CHAT.equals(path)) {
            boolean known = PATH_COMPLETIONS.equals(path) || PATH_EMBEDDINGS.equals(path);
            // /* 兜住了所有路径，这里必须显式收口：
            // 已规划但 M1 不做的端点回 501，打错的 URL 回 404，都不该被当成 JSON 解析失败回 400。
            Responder.error(request, known ? 501 : 404,
                    known ? "端点尚未实现: " + path : "unknown endpoint: " + path,
                    "invalid_request_error", known ? "not_implemented" : "unknown_endpoint");
            future.complete(null);
            return;
        }
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            Responder.error(request, 405, "method not allowed: " + request.getMethod(),
                    "invalid_request_error", "method_not_allowed");
            future.complete(null);
            return;
        }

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

        RouteDecision decision = router.decide(model, path, headers(request));
        if (decision.isEmpty()) {
            Responder.error(request, 404,
                    "模型未配置或没有可用的上游: " + model + "（可用别名 auto / fast / cheap / strong）",
                    "invalid_request_error", "model_not_found");
            future.complete(null);
            return;
        }

        boolean stream = Boolean.TRUE.equals(payload.getBoolean("stream"));
        // 透传给上游的整包参数：只摘掉 model 与 stream，这两个由 feat-ai 按候选负责改写
        JSONObject forwardBody = (JSONObject) payload.clone();
        forwardBody.remove("model");
        forwardBody.remove("stream");
        if (stream) {
            // 不带这个参数，OpenAI 流式响应不会回 usage，后面的计量只能靠估算
            JSONObject options = forwardBody.getJSONObject("stream_options");
            if (options == null) {
                options = new JSONObject();
                forwardBody.put("stream_options", options);
            }
            options.put("include_usage", true);
        }

        Ctx ctx = new Ctx(request, model, stream, forwardBody, decision, future);
        if (request instanceof HttpEndpoint) {
            inflight.put((HttpEndpoint) request, ctx);
        }
        // 每请求打一条 INFO 会在高并发下变成 stdout 串行点，排障信息用 DEBUG 就够
        LOGGER.debug("route {} -> {}", model, decision.describe());
        attempt(ctx);
    }

    /**
     * 由 {@code RouterHandler#onClose} 调用：连接已断，若还有在途请求就取消它。
     */
    public void onConnectionClose(HttpEndpoint endpoint) {
        Ctx ctx = inflight.remove(endpoint);
        if (ctx != null) {
            onClientGone(ctx);
        }
    }

    public int inflightCount() {
        return inflight.size();
    }

    // ------------------------------------------------------------------ 转发

    private void attempt(final Ctx ctx) {
        if (ctx.index >= ctx.decision.candidates().size()) {
            String reason = ctx.lastError == null ? "所有上游均不可用" : ctx.lastError;
            Responder.error(ctx.request, 502, reason, "upstream_error", "no_available_provider");
            finish(ctx, 502);
            return;
        }

        final Candidate candidate = ctx.decision.candidates().get(ctx.index);
        ctx.candidate = candidate;
        ctx.provider = candidate.provider().name();

        HttpRest rest;
        try {
            // 上游调用走 feat-ai：URL、鉴权、协议形态都由 Provider 负责
            Provider provider = ProviderFactory.create(candidate.provider(), candidate.upstreamModel(),
                    body -> body.putAll(ctx.forwardBody));
            rest = provider.createRequest(Collections.<Message>emptyList(), ctx.stream, null);
        } catch (Throwable t) {
            ctx.lastError = "创建上游请求失败(" + ctx.provider + "): " + t.getMessage();
            ctx.index++;
            attempt(ctx);
            return;
        }

        rest.onResponseHeader(upstream -> onUpstreamHeader(ctx, upstream));
        rest.onResponseBody(new Stream() {
            @Override
            public void stream(tech.smartboot.feat.core.client.HttpResponse response, byte[] bytes, boolean end) {
                onUpstreamBody(ctx, bytes, end);
            }
        });
        rest.onFailure(throwable -> onUpstreamFailure(ctx, throwable));
        ctx.current = rest;
        rest.submit();
    }

    private void onUpstreamHeader(Ctx ctx, tech.smartboot.feat.core.client.HttpResponse upstream) {
        if (ctx.finished.get()) {
            return;
        }
        ctx.upstreamStatus = upstream.statusCode();
        if (ctx.upstreamStatus < 200 || ctx.upstreamStatus >= 300) {
            // 先不提交给客户端：还有机会换下一个上游
            ctx.errBuf = new ByteArrayOutputStream(1024);
            return;
        }

        HttpResponse out = ctx.request.getResponse();
        try {
            String contentType = upstream.getContentType();
            out.setHttpStatus(ctx.upstreamStatus, "OK");
            out.setHeader("Content-Type", contentType == null ? "application/json;charset=utf-8" : contentType);
            out.setHeader("X-Ferry-Provider", ctx.provider);
            out.setHeader("X-Ferry-Model", ctx.candidate.upstreamModel());
            String trace = ctx.decision.describe();
            if (isAscii(trace)) {
                out.setHeader("X-Ferry-Route", trace);
            }
            if (ctx.stream) {
                out.setHeader("Cache-Control", "no-cache");
                out.setHeader("X-Accel-Buffering", "no");
            }
            // 立刻提交响应头，首字节才能第一时间到客户端
            out.getOutputStream().flush();
            ctx.committed = true;
            ctx.firstByteNanos = System.nanoTime();
        } catch (IOException e) {
            onClientGone(ctx);
        }
    }

    private void onUpstreamBody(Ctx ctx, byte[] bytes, boolean end) {
        if (ctx.finished.get()) {
            return;
        }
        if (end) {
            if (ctx.committed) {
                complete(ctx);
            } else {
                onUpstreamErrorBodyComplete(ctx);
            }
            return;
        }
        if (bytes.length == 0) {
            return;
        }
        if (!ctx.committed) {
            // 上游返回的是错误响应，先把 body 攒下来，降级失败时原样透给客户端
            if (ctx.errBuf != null && ctx.errBuf.size() < MAX_ERROR_BODY) {
                ctx.errBuf.write(bytes, 0, bytes.length);
            }
            return;
        }
        if (clientGone(ctx)) {
            onClientGone(ctx);
            return;
        }
        try {
            HttpResponse out = ctx.request.getResponse();
            out.write(bytes);
            out.getOutputStream().flush();
        } catch (IOException e) {
            onClientGone(ctx);
        }
    }

    private void onUpstreamErrorBodyComplete(Ctx ctx) {
        int status = ctx.upstreamStatus;
        if (shouldFallback(status) && ctx.index + 1 < ctx.decision.candidates().size()) {
            ctx.index++;
            ctx.errBuf = null;
            ctx.lastError = "upstream " + ctx.provider + " returned " + status;
            attempt(ctx);
            return;
        }
        String body = ctx.errBuf == null ? "" : new String(ctx.errBuf.toByteArray(), UTF8);
        if (body.isEmpty()) {
            body = "{\"error\":{\"message\":\"upstream returned " + status + "\",\"type\":\"upstream_error\"}}";
        }
        Responder.json(ctx.request, status, body);
        finish(ctx, status);
    }

    private void onUpstreamFailure(Ctx ctx, Throwable throwable) {
        if (ctx.finished.get()) {
            return;
        }
        ctx.lastError = throwable.getMessage() == null ? throwable.toString() : throwable.getMessage();
        LOGGER.debug("上游失败 provider={} model={}: {}", ctx.provider, ctx.model, ctx.lastError);

        if (!ctx.committed) {
            if (ctx.index + 1 < ctx.decision.candidates().size()) {
                ctx.index++;
                attempt(ctx);
                return;
            }
            Responder.error(ctx.request, 502, ctx.lastError, "upstream_error", "upstream_unavailable");
            finish(ctx, 502);
            return;
        }

        // 已经向客户端输出过内容：改不了状态码，只能断开，让客户端知道流被中断
        try {
            ctx.request.getResponse().close();
        } catch (Throwable ignored) {
            // 连接可能已经没了
        }
        finish(ctx, 502);
    }

    private void complete(Ctx ctx) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        detach(ctx);
        try {
            ctx.request.getResponse().close();
        } catch (Throwable ignored) {
            // 正常结束时 close 失败不影响语义
        }
        finishFuture(ctx);
        // 只有流式请求才有真正的"首字"概念，非流式的耗时属于端到端延迟，混在一起会把 EWMA 带偏
        if (ctx.stream && ctx.firstByteNanos > 0) {
            latency.observe(ctx.candidate.key(), ctx.firstByteNanos - ctx.startNanos);
        }
    }

    /**
     * 客户端断开：停止下游写入、取消上游。
     * <p>
     * 这里**故意不 finishFuture**：连接已经死了，feat 在 future 完成回调里还会走
     * keepConnection -> finishResponse -> 关闭已关闭的 writeBuffer，刷一屏 SEVERE。
     * 用户关页面是正常事件，不该在日志里长成故障的样子。
     */
    private void onClientGone(Ctx ctx) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        detach(ctx);
        HttpRest current = ctx.current;
        if (current != null) {
            try {
                current.close();
            } catch (Throwable t) {
                LOGGER.debug("取消上游请求失败: {}", t.getMessage());
            }
        }
    }

    private void finish(Ctx ctx, int status) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        detach(ctx);
        finishFuture(ctx);
        LOGGER.debug("完成请求 model={} provider={} status={}", ctx.model, ctx.provider, status);
    }

    private static void finishFuture(Ctx ctx) {
        ctx.future.complete(null);
    }

    /**
     * 从在途表摘除。不摘的话，连接号复用时会拿旧 Ctx 去取消新请求。
     */
    private void detach(Ctx ctx) {
        if (ctx.request instanceof HttpEndpoint) {
            inflight.remove((HttpEndpoint) ctx.request);
        }
    }

    private static boolean shouldFallback(int status) {
        return status == 429 || status >= 500;
    }

    private static boolean clientGone(Ctx ctx) {
        if (ctx.request instanceof HttpEndpoint) {
            AioSession session = ((HttpEndpoint) ctx.request).getAioSession();
            return session == null || session.isInvalid();
        }
        return false;
    }

    private static boolean isAscii(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7f) {
                return false;
            }
        }
        return true;
    }

    /**
     * 请求头转小写 map，供路由匹配（header 条件）与 canary 分桶使用。
     */
    private static Map<String, String> headers(HttpRequest request) {
        Map<String, String> map = new HashMap<String, String>();
        Collection<String> names = request.getHeaderNames();
        if (names != null) {
            for (String name : names) {
                String value = request.getHeader(name);
                if (value != null) {
                    map.put(name.toLowerCase(), value);
                }
            }
        }
        return map;
    }

    private byte[] readBody(HttpRequest request) throws IOException {
        int max = store.current().maxBodySize();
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

    /**
     * 一次请求的全部可变状态。所有回调都在 I/O 线程上跑，字段用 volatile 保护跨回调可见性。
     */
    private static final class Ctx {
        private final HttpRequest request;
        private final String model;
        private final boolean stream;
        /**
         * 透传给上游的整包参数（不含 model / stream）
         */
        private final JSONObject forwardBody;
        private final RouteDecision decision;
        private final CompletableFuture<Void> future;
        private final AtomicBoolean finished = new AtomicBoolean();
        private final long startNanos = System.nanoTime();

        private int index;
        private volatile Candidate candidate;
        private volatile String provider;
        private volatile int upstreamStatus;
        private volatile boolean committed;
        private volatile long firstByteNanos;
        private volatile String lastError;
        private volatile HttpRest current;
        private ByteArrayOutputStream errBuf;

        private Ctx(HttpRequest request, String model, boolean stream, JSONObject forwardBody,
                    RouteDecision decision, CompletableFuture<Void> future) {
            this.request = request;
            this.model = model;
            this.stream = stream;
            this.forwardBody = forwardBody;
            this.decision = decision;
            this.future = future;
        }
    }
}

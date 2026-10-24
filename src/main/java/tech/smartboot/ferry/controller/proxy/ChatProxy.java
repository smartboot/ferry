/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.proxy;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import io.github.smartboot.socket.transport.AioSession;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.core.client.Header;
import tech.smartboot.feat.core.client.HttpClient;
import tech.smartboot.feat.core.client.HttpPost;
import tech.smartboot.feat.core.client.HttpRest;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.HttpResponse;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.ferry.core.config.ModelApiConfig;
import tech.smartboot.ferry.core.config.ServiceConfig;
import tech.smartboot.ferry.core.route.Candidate;
import tech.smartboot.ferry.provider.ServiceRegistry;
import tech.smartboot.ferry.controller.Responder;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 数据面的转发引擎：调用上游 -> 写回客户端 -> 失败降级。**不做路由决策**——
 * 端点分发与模型匹配在 {@code ApiRoute}（模型 API 内的路由逻辑）里完成，
 * 这里拿到的是已经选好的候选链。
 * <p>
 * 协议同构（客户端与上游都说 OpenAI 协议）是这条链路的前提，因此转发走
 * <b>透明 body 透传</b>：请求体只改写 {@code model}（换候选时随上游模型名变化），
 * 其余字段原样送上游；上游响应按网络 chunk 原样写回，SSE 不切帧、不重组——
 * usage 帧、{@code tool_calls} 增量、logprobs 等此前经实体中转会丢的字段全部存活。
 * 上游统一走 feat-core 的 {@link HttpClient}（每 service 一个池化实例，由
 * {@link ServiceRegistry} 集中持有，见 ADR-0008），URL、鉴权头由网关自己拼装。
 * <p>
 * 四条不能妥协的约束（与 docs/04 §4.1 一致）：
 * <ol>
 *   <li>流式每收到一个 chunk 立刻写给客户端并 flush，绝不聚合成完整响应；</li>
 *   <li>只有在"还没向客户端提交响应头"时才能降级换上游（非流式整个缓冲完才提交，
 *       天然满足；流式在首个 chunk 提交）；</li>
 *   <li>每条终止路径都必须 {@code complete} 掉 future（客户端断连除外，见 {@link #onClientGone}）；</li>
 *   <li>降级后旧候选的回调必须被丢弃，不能把上一个上游的残帧混进新响应。</li>
 * </ol>
 * <p>
 * Bean 名必须是 "proxy"：ChatRoute 按字段名 @Autowired 注入（registerBean 的 key
 * 与字段名一致的硬规则），不显式命名会退回类名推导的 "chatProxy"，装配期报
 * bean[proxy] not ready。
 */
@Bean("proxy")
public final class ChatProxy {
    private static final Logger LOGGER = LoggerFactory.getLogger(ChatProxy.class);
    private static final Charset UTF8 = Charset.forName("UTF-8");
    /**
     * 客户端要流式响应时，上游收尾失败要补发的 SSE 终止事件。
     * 这是整个类里唯一"合成"的帧：上游中断了，SDK 需要一个能识别的错误事件。
     */
    private static final String SSE_DATA = "data: ";
    private static final String SSE_END = "\n\n";
    /**
     * 非流式响应的缓冲上限。缓冲是为了让"读完才提交"成立（响应体中断时还能降级），
     * 正常的 chat completion 远小于这个量级。
     */
    private static final int MAX_RELAY_BODY = 16 * 1024 * 1024;
    /**
     * 非 200 响应的错误体只攒这么多，够提取 OpenAI 的 error.message 即可。
     */
    private static final int MAX_ERROR_BODY = 64 * 1024;
    /**
     * openai 协议的 chat 端点（挂在 service 的 base-url 之后，
     * 与 feat-ai 的 OpenAiProvider 拼法一致：base-url 写到端点前一层）。
     */
    private static final String UPSTREAM_CHAT_PATH = "/chat/completions";

    /**
     * Provider 连接的持有者（service 名 -> 池化 HttpClient）。连接的创建、复用与
     * M2 的换代退役都归它，这里只取用。Bean 名 "serviceRegistry" 与字段名一致（注入硬规则）。
     */
    @Autowired
    private ServiceRegistry serviceRegistry;

    /**
     * 连接 -> 在途请求。feat 在连接关闭时回调 {@code onClose}（经 {@code ApiRoute} 转发），
     * 靠这张表把"客户端跑了"翻译成"取消上游"。
     */
    private final Map<HttpEndpoint, Ctx> inflight = new ConcurrentHashMap<HttpEndpoint, Ctx>();

    public ChatProxy() {
    }

    /**
     * feat-cloud 的 @Autowired 注入点。
     */
    public void setServiceRegistry(ServiceRegistry serviceRegistry) {
        this.serviceRegistry = serviceRegistry;
    }

    /**
     * 转发一条已完成选路的请求。
     *
     * @param api        命中的模型 API（路由头信息）
     * @param model      客户端请求的模型名（日志与 X-Ferry-Route 头用）
     * @param candidates 选路结论：按序尝试的候选链（首个成功即返回）
     * @param payload    客户端原始请求体（从这里取 {@code stream}，转发时整体透传）
     */
    public void forward(HttpRequest request, CompletableFuture<Void> future,
                        ModelApiConfig api, String model, List<Candidate> candidates, JSONObject payload) {
        boolean stream = Boolean.TRUE.equals(payload.getBoolean("stream"));
        Ctx ctx = new Ctx(request, api.name(), model, candidates, payload, stream, future);
        if (request instanceof HttpEndpoint) {
            inflight.put((HttpEndpoint) request, ctx);
        }
        // 每请求打一条 INFO 会在高并发下变成 stdout 串行点，排障信息用 DEBUG 就够
        LOGGER.debug("route {} -> {}", model, describe(ctx.api, model, candidates));
        attempt(ctx);
    }

    // ------------------------------------------------------------------ 调用

    private void attempt(final Ctx ctx) {
        if (ctx.index >= ctx.candidates.size()) {
            String reason = ctx.lastError == null ? "所有上游均不可用" : ctx.lastError;
            Responder.error(ctx.request, 502, reason, "upstream_error", "no_available_provider");
            finish(ctx);
            return;
        }

        final Candidate candidate = ctx.candidates.get(ctx.index);
        final int attemptId = ++ctx.attemptId;
        ctx.candidate = candidate;
        ctx.provider = candidate.service().name();

        final HttpPost rest;
        try {
            rest = createRequest(candidate, ctx.payload);
        } catch (Throwable t) {
            ctx.lastError = "创建上游请求失败(" + ctx.provider + "): " + t.getMessage();
            ctx.index++;
            attempt(ctx);
            return;
        }
        ctx.rest = rest;

        // 上游响应体：chunk 逐个回调（gzip 已透明解压），end=true 表示收完。
        // 200 = 透传（流式直写 / 非流式缓冲）；非 200 = 攒错误体，收完再降级。
        rest.onResponseBody((tech.smartboot.feat.core.client.HttpResponse resp, byte[] bytes, boolean end) -> {
            if (ctx.attemptId != attemptId || ctx.finished.get()) {
                return;
            }
            try {
                onUpstreamBody(ctx, resp, bytes, end);
            } catch (Throwable t) {
                LOGGER.debug("转发上游响应失败 api={} model={}: {}", ctx.api, ctx.model, t.getMessage());
                failAttempt(ctx, "转发上游响应失败: " + t.getMessage());
            }
        });
        // future 终态兜底：传输层失败（连接中断等）走这里；正常收尾时 body 回调已处理完，
        // 这里只兜"没收到 end 但 future 已完成"的异常形状。
        rest.submit().whenComplete((resp, t) -> {
            if (ctx.attemptId != attemptId || ctx.finished.get()) {
                return;
            }
            if (t != null) {
                String message = t.getMessage() == null ? t.toString() : t.getMessage();
                failAttempt(ctx, "上游失败(" + ctx.provider + "): " + message);
                return;
            }
            failAttempt(ctx, "上游响应提前结束(" + ctx.provider + ")");
        });
    }

    /**
     * 构造一次候选的上游请求。请求体 = 客户端原 payload 克隆后改写 {@code model}，
     * 其余字段（messages / stream / tools / 未知字段）一个不动。
     * 客户端从 {@link ServiceRegistry} 按候选的 service 取（连接复用、参数已在建池时调好）。
     */
    private HttpPost createRequest(Candidate candidate, JSONObject payload) {
        final ServiceConfig service = candidate.service();
        HttpClient client = serviceRegistry.connection(service).client();
        JSONObject body = (JSONObject) payload.clone();
        body.put("model", candidate.upstreamModel());
        HttpPost rest = client.post(UPSTREAM_CHAT_PATH);
        final String apiKey = service.apiKey();
        if (apiKey != null && !apiKey.isEmpty()) {
            rest.header((Header header) -> header.add("Authorization", "Bearer " + apiKey));
        }
        // 注意顺序：body().write 会触发请求提交，header 必须在此之前设置
        return rest.postJson(body);
    }

    // ------------------------------------------------------------------ 上游响应

    /**
     * 上游响应体的每个 chunk。200 且流式：逐 chunk 写回（首个 chunk 时提交响应头）；
     * 200 且非流式：缓冲到收完再一次性写回；非 200：攒错误体，收完统一走失败/降级。
     */
    private void onUpstreamBody(Ctx ctx, tech.smartboot.feat.core.client.HttpResponse resp,
                                byte[] bytes, boolean end) {
        if (resp.statusCode() != 200) {
            if (bytes.length > 0 && ctx.errorBody.length() < MAX_ERROR_BODY) {
                ctx.errorBody.append(new String(bytes, UTF8));
            }
            if (end) {
                failAttempt(ctx, upstreamError(ctx, resp, ctx.errorBody.toString()));
            }
            return;
        }

        if (ctx.stream) {
            if (bytes.length > 0) {
                if (!ensureStreamCommitted(ctx, resp)) {
                    return;
                }
                writeRaw(ctx, bytes);
            }
            if (end) {
                closeAndFinish(ctx);
            }
            return;
        }

        // 非流式：缓冲完再提交。期间上游中断仍可降级（尚未提交响应头）。
        if (bytes.length > 0) {
            ctx.buffer.write(bytes, 0, bytes.length);
            if (ctx.buffer.size() > MAX_RELAY_BODY) {
                failAttempt(ctx, "上游响应体超过 " + MAX_RELAY_BODY + " 字节上限");
                return;
            }
        }
        if (end) {
            writeBuffered(ctx, resp);
        }
    }

    /**
     * 非流式收尾：一次性写回缓冲的完整响应体，Content-Type 透传上游的。
     */
    private void writeBuffered(Ctx ctx, tech.smartboot.feat.core.client.HttpResponse upstream) {
        if (clientGone(ctx)) {
            onClientGone(ctx);
            return;
        }
        byte[] bytes = ctx.buffer.toByteArray();
        HttpResponse out = ctx.request.getResponse();
        try {
            out.setHttpStatus(200, "OK");
            String contentType = upstream.getContentType();
            out.setHeader("Content-Type", contentType != null && !contentType.isEmpty()
                    ? contentType : "application/json;charset=utf-8");
            out.setHeader("Content-Length", String.valueOf(bytes.length));
            applyRouteHeaders(ctx);
            out.write(bytes);
        } catch (Throwable t) {
            onClientGone(ctx);
            return;
        } finally {
            try {
                out.close();
            } catch (Throwable ignored) {
                // 连接已断时 close 失败不影响语义
            }
        }
        finish(ctx);
    }

    /**
     * 一次候选失败：还没提交响应头就换下一个，否则按已提交处理。
     */
    private void failAttempt(Ctx ctx, String message) {
        if (ctx.finished.get()) {
            return;
        }
        ctx.lastError = message;
        LOGGER.debug("上游失败 api={} model={}: {}", ctx.api, ctx.model, message);

        if (!ctx.committed && ctx.index + 1 < ctx.candidates.size()) {
            ctx.index++;
            attempt(ctx);
            return;
        }

        if (!ctx.committed) {
            Responder.error(ctx.request, 502, message, "upstream_error", "upstream_unavailable");
            finish(ctx);
            return;
        }

        // 已经向客户端输出过内容：改不了状态码，发一个错误事件再收流，SDK 能识别这是中断而不是正常结束
        if (ctx.finished.compareAndSet(false, true)) {
            writeRaw(ctx, (SSE_DATA + errorJson(message) + SSE_END).getBytes(UTF8));
            writeRaw(ctx, (SSE_DATA + "[DONE]" + SSE_END).getBytes(UTF8));
            detach(ctx);
            closeQuietly(ctx);
            finishFuture(ctx);
        }
    }

    /**
     * 从上游的非 200 响应体里提取 OpenAI 的 {@code error.message}；提不出来就截原文。
     * 消息里带上状态码与 provider，客户端排障不用猜是哪一跳挂了。
     */
    private static String upstreamError(Ctx ctx, tech.smartboot.feat.core.client.HttpResponse resp, String body) {
        String message = null;
        if (body != null && !body.isEmpty()) {
            try {
                JSONObject json = JSON.parseObject(body);
                if (json != null && json.getJSONObject("error") != null) {
                    message = json.getJSONObject("error").getString("message");
                }
            } catch (Throwable ignored) {
                // 非 JSON 错误体，截原文兜底
            }
            if (message == null) {
                message = body.length() > 200 ? body.substring(0, 200) + "..." : body;
            }
        }
        return "上游失败(" + ctx.provider + "): HTTP " + resp.statusCode()
                + (message == null ? "" : " " + message);
    }

    // ------------------------------------------------------------------ 写回

    /**
     * 流式：首个 chunk 到达时提交响应头。Content-Type 透传上游的，
     * 拿不到才退回事件流的默认值。
     */
    private boolean ensureStreamCommitted(Ctx ctx, tech.smartboot.feat.core.client.HttpResponse upstream) {
        if (ctx.committed) {
            return true;
        }
        if (clientGone(ctx)) {
            onClientGone(ctx);
            return false;
        }
        try {
            HttpResponse out = ctx.request.getResponse();
            out.setHttpStatus(200, "OK");
            String contentType = upstream.getContentType();
            out.setHeader("Content-Type", contentType != null && !contentType.isEmpty()
                    ? contentType : "text/event-stream;charset=utf-8");
            out.setHeader("Cache-Control", "no-cache");
            out.setHeader("X-Accel-Buffering", "no");
            applyRouteHeaders(ctx);
            // 立刻提交响应头，首字节才能第一时间到客户端
            out.getOutputStream().flush();
            ctx.committed = true;
            return true;
        } catch (Throwable t) {
            onClientGone(ctx);
            return false;
        }
    }

    /**
     * 路由结果写进响应头，客户端排障时能直接看到"这一跳打到哪、为什么"。
     */
    private static void applyRouteHeaders(Ctx ctx) {
        HttpResponse out = ctx.request.getResponse();
        out.setHeader("X-Ferry-Provider", ctx.provider);
        out.setHeader("X-Ferry-Model", ctx.candidate.upstreamModel());
        String trace = describe(ctx.api, ctx.model, ctx.candidates);
        if (isAscii(trace)) {
            out.setHeader("X-Ferry-Route", trace);
        }
    }

    /**
     * 形如 {@code api=chat model=qwen-plus chain=qwen/qwen-plus>private/qwen2-72b-instruct}，
     * 前 3 跳足够定位问题，不把整条链塞进响应头。
     */
    private static String describe(String api, String model, List<Candidate> candidates) {
        StringBuilder sb = new StringBuilder(96);
        sb.append("api=").append(api)
                .append(" model=").append(model)
                .append(" chain=");
        int limit = Math.min(candidates.size(), 3);
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append('>');
            }
            sb.append(candidates.get(i));
        }
        return sb.toString();
    }

    private boolean writeRaw(Ctx ctx, byte[] bytes) {
        try {
            HttpResponse out = ctx.request.getResponse();
            out.write(bytes);
            out.getOutputStream().flush();
            return true;
        } catch (Throwable t) {
            onClientGone(ctx);
            return false;
        }
    }

    private static String errorJson(String message) {
        JSONObject error = new JSONObject();
        error.put("message", message == null ? "upstream error" : message);
        error.put("type", "upstream_error");
        JSONObject root = new JSONObject();
        root.put("error", error);
        return root.toJSONString();
    }

    // ------------------------------------------------------------------ 生命周期

    private void finish(Ctx ctx) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        detach(ctx);
        finishFuture(ctx);
    }

    /**
     * 流式正常收尾：上游 [DONE] 已经透传给客户端，这里只负责关闭与收口。
     */
    private void closeAndFinish(Ctx ctx) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        detach(ctx);
        closeQuietly(ctx);
        finishFuture(ctx);
    }

    /**
     * 连接断开（{@code ApiRoute#onClose} 转发过来）：客户端不要这个回答了，
     * 立刻关掉上游连接——上游的生成被打断，不再继续烧 token。
     */
    public void onConnectionClosed(HttpEndpoint request) {
        Ctx ctx = inflight.remove(request);
        if (ctx == null) {
            return;
        }
        onClientGone(ctx);
    }

    /**
     * 客户端断开：停止写回，并取消上游请求。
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
        HttpRest rest = ctx.rest;
        if (rest != null) {
            try {
                rest.close();
            } catch (Throwable ignored) {
                // 连接可能尚未建立，close 只做尽力取消
            }
        }
        LOGGER.debug("客户端断开，已取消上游 api={} model={} provider={}", ctx.api, ctx.model, ctx.provider);
    }

    private void detach(Ctx ctx) {
        if (ctx.request instanceof HttpEndpoint) {
            inflight.remove((HttpEndpoint) ctx.request);
        }
    }

    private static void finishFuture(Ctx ctx) {
        ctx.future.complete(null);
    }

    private static void closeQuietly(Ctx ctx) {
        try {
            ctx.request.getResponse().close();
        } catch (Throwable ignored) {
            // 正常结束或连接已断，close 失败不影响语义
        }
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

    // ------------------------------------------------------------------ 请求转发

    /**
     * 一次请求的全部可变状态。所有回调都在 I/O 线程上跑，字段用 volatile 保护跨回调可见性。
     */
    private static final class Ctx {
        private final HttpRequest request;
        private final String api;
        private final String model;
        /**
         * 选路结论：按序尝试的候选链（不可变，{@code ApiRoute#decide} 的返回值）
         */
        private final List<Candidate> candidates;
        /**
         * 客户端原始请求体，每个候选克隆后改写 model 转发
         */
        private final JSONObject payload;
        /**
         * 客户端是否要流式响应（决定上游响应是逐 chunk 透传还是缓冲）
         */
        private final boolean stream;
        private final CompletableFuture<Void> future;
        private final AtomicBoolean finished = new AtomicBoolean();
        /**
         * 非流式响应的缓冲区（读完才提交，期间仍可降级）
         */
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(1024);
        /**
         * 非 200 响应的错误体累积（提取 error.message 用）
         */
        private final StringBuilder errorBody = new StringBuilder(256);
        private int index;
        /**
         * 候选序号。降级后自增，旧候选的迟到回调据此丢弃。
         */
        private volatile int attemptId;
        /**
         * 当前候选的未完成上游请求，断连时 close 它以取消上游
         */
        private volatile HttpRest rest;
        private volatile Candidate candidate;
        private volatile String provider;
        private volatile boolean committed;
        private volatile String lastError;

        private Ctx(HttpRequest request, String api, String model, List<Candidate> candidates,
                    JSONObject payload, boolean stream, CompletableFuture<Void> future) {
            this.request = request;
            this.api = api;
            this.model = model;
            this.candidates = candidates;
            this.payload = payload;
            this.stream = stream;
            this.future = future;
        }
    }
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.server.proxy;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.github.smartboot.socket.transport.AioSession;
import tech.smartboot.feat.ai.FeatAI;
import tech.smartboot.feat.ai.chat.ChatModel;
import tech.smartboot.feat.ai.chat.ChatStreamListener;
import tech.smartboot.feat.ai.chat.entity.ChatResponse;
import tech.smartboot.feat.ai.chat.entity.Message;
import tech.smartboot.feat.ai.chat.entity.ToolCall;
import tech.smartboot.feat.ai.chat.entity.Usage;
import tech.smartboot.feat.core.common.io.BodyInputStream;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.HttpResponse;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.ferry.core.config.ConfigStore;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.core.config.ModelApiConfig;
import tech.smartboot.ferry.core.config.ServiceConfig;
import tech.smartboot.ferry.core.route.Candidate;
import tech.smartboot.ferry.core.route.ModelRouter;
import tech.smartboot.ferry.core.route.RouteDecision;
import tech.smartboot.ferry.provider.UpstreamIo;
import tech.smartboot.ferry.server.Responder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 数据面的转发核心：解析 -> 选路 -> {@code FeatAI.chatModel} 调用 -> 写回客户端 -> 失败降级。
 * <p>
 * 上游统一走 {@link ChatModel#chat} / {@link ChatModel#chatStream}，URL、鉴权、超时、SSE 切帧都由 feat-ai 负责，
 * Ferry 不拼上游 HTTP、不解析上游 SSE。消息只搬文本（字符串或 {@code {type:text}} 数组），
 * {@code tool_calls} 与多模态不参与；usage 拿不到（流式丢帧、非流式不解析）、断连取消不了上游——
 * 这些边界都记在 docs/09 §9.4。
 * <p>
 * 入口按阿里云 Model API 的语义组织：请求 URI 先按 base-path 命中模型 API，
 * 请求体 {@code model} 与条目精确匹配，候选是变体池 + fallback 链。
 * <p>
 * 四条不能妥协的约束：
 * <ol>
 *   <li>流式每收到一个增量立刻写给客户端并 flush，绝不聚合成完整响应；</li>
 *   <li>只有在"还没向客户端提交响应头"时才能降级换上游；</li>
 *   <li>每条终止路径都必须 {@code complete} 掉 future（客户端断连除外，见 {@link #onClientGone}）；</li>
 *   <li>降级后旧候选的回调必须被丢弃，不能把上一个上游的残帧混进新响应。</li>
 * </ol>
 */
public final class ChatProxy {
    private static final Logger LOGGER = LoggerFactory.getLogger(ChatProxy.class);
    private static final Charset UTF8 = Charset.forName("UTF-8");
    /** openai 协议的默认路由（挂在 base-path 之后） */
    private static final String EP_CHAT = "/v1/chat/completions";
    private static final String EP_COMPLETIONS = "/v1/completions";
    private static final String EP_EMBEDDINGS = "/v1/embeddings";
    private static final String EP_MODELS = "/v1/models";
    private static final String SSE_DATA = "data: ";
    private static final String SSE_END = "\n\n";
    /**
     * 请求体大小上限。以前是 ferry.yaml 的 server.max-body-size，
     * server 段归 feat.yaml 后不再可配；需要可配时应在 feat.yaml 支持 long 字段。
     */
    private static final int MAX_BODY_SIZE = 8 * 1024 * 1024;

    /**
     * 首包超时的计时器（阿里云 first-token-timeout 语义）。单线程守护线程就够——
     * 到点只做一次判断与一次异步降级，不承载数据面吞吐。
     */
    private static final ScheduledExecutorService FIRST_BYTE_TIMER = Executors.newSingleThreadScheduledExecutor(
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread thread = new Thread(r, "ferry-first-byte-timer");
                    thread.setDaemon(true);
                    return thread;
                }
            });

    private final ConfigStore store;
    private final ModelRouter router;

    /**
     * 连接 -> 在途请求。feat 在连接关闭时回调 {@code onClose}，
     * 靠这张表把"客户端跑了"翻译成"停止写回"。
     */
    private final Map<HttpEndpoint, Ctx> inflight = new ConcurrentHashMap<HttpEndpoint, Ctx>();

    public ChatProxy(ConfigStore store, ModelRouter router) {
        this.store = store;
        this.router = router;
    }

    public void handle(HttpRequest request, CompletableFuture<Void> future) {
        // 1. 按 base-path 命中模型 API（最长前缀优先），得到入口内的端点路径
        FerryConfig config = store.current();
        ModelApiConfig api = config.matchApi(request.getRequestURI());
        String endpoint = api == null ? request.getRequestURI() : api.strip(request.getRequestURI());
        if (api == null || !endpoint.startsWith("/")) {
            // /* 兜住了所有路径，这里必须显式收口：打错的 URL 回 404，
            // 不该被当成 JSON 解析失败回 400。
            Responder.error(request, 404, "unknown endpoint: " + request.getRequestURI(),
                    "invalid_request_error", "unknown_endpoint");
            future.complete(null);
            return;
        }

        // 2. 端点分发：models 列表 / chat 主链路 / 已规划未实现的端点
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
        boolean known = EP_CHAT.equals(endpoint) || EP_COMPLETIONS.equals(endpoint) || EP_EMBEDDINGS.equals(endpoint);
        if (!known) {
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

        // 3. 请求体解析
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

        // 4. 选路：model 与入口的模型条目精确匹配
        RouteDecision decision = router.decide(api, model);
        if (decision.isEmpty()) {
            Responder.error(request, 404,
                    "模型未配置: " + model + "（该入口下可用: " + api.exposedModels() + "）",
                    "invalid_request_error", "model_not_found");
            future.complete(null);
            return;
        }

        boolean stream = Boolean.TRUE.equals(payload.getBoolean("stream"));
        // 消息走 Message 实体；其余参数原样透传给上游，只摘掉由 feat-ai 负责改写的 model / stream。
        List<Message> messages = toMessages(payload.getJSONArray("messages"));
        JSONObject extra = (JSONObject) payload.clone();
        extra.remove("model");
        extra.remove("stream");
        extra.remove("messages");

        Ctx ctx = new Ctx(request, api.name(), api.firstTokenTimeoutMs(), model, stream, messages, extra, decision, future);
        if (request instanceof HttpEndpoint) {
            inflight.put((HttpEndpoint) request, ctx);
        }
        // 每请求打一条 INFO 会在高并发下变成 stdout 串行点，排障信息用 DEBUG 就够
        LOGGER.debug("route {} -> {}", model, decision.describe());
        attempt(ctx);
    }

    /**
     * 由 {@code RouterHandler#onClose} 调用：连接已断，停止后续写回。
     */
    public void onConnectionClose(HttpEndpoint endpoint) {
        Ctx ctx = inflight.remove(endpoint);
        if (ctx != null) {
            onClientGone(ctx);
        }
    }

    // ------------------------------------------------------------------ 调用

    private void attempt(final Ctx ctx) {
        if (ctx.index >= ctx.decision.candidates().size()) {
            String reason = ctx.lastError == null ? "所有上游均不可用" : ctx.lastError;
            Responder.error(ctx.request, 502, reason, "upstream_error", "no_available_provider");
            finish(ctx);
            return;
        }

        final Candidate candidate = ctx.decision.candidates().get(ctx.index);
        final int attemptId = ++ctx.attemptId;
        ctx.candidate = candidate;
        ctx.provider = candidate.service().name();
        cancelFirstByteTimer(ctx);

        final ChatModel model;
        try {
            model = createModel(candidate, ctx.extra);
        } catch (Throwable t) {
            ctx.lastError = "创建上游请求失败(" + ctx.provider + "): " + t.getMessage();
            ctx.index++;
            attempt(ctx);
            return;
        }

        if (ctx.stream) {
            startStream(ctx, model, attemptId);
        } else {
            startChat(ctx, model, attemptId);
        }
    }

    /**
     * 一次候选 = 一个 {@link ChatModel}。模型名随候选变化，所以不能跨候选复用。
     */
    private static ChatModel createModel(Candidate candidate, JSONObject extra) {
        final ServiceConfig service = candidate.service();
        return FeatAI.chatModel(o -> o
                .baseUrl(service.baseUrl())
                .apiKey(service.apiKey())
                .model(candidate.upstreamModel())
                .httpOptions(UpstreamIo.tuning(service))
                .extraBody(body -> body.putAll(extra)));
    }

    /**
     * 非流式：{@code ChatModel#chat} 返回聚合后的 {@link ChatResponse}，网关按 OpenAI 结构写回。
     */
    private void startChat(final Ctx ctx, ChatModel model, final int attemptId) {
        scheduleFirstByteTimer(ctx, attemptId);
        model.chat(ctx.messages, null).whenComplete((response, throwable) -> {
            if (ctx.attemptId != attemptId || ctx.finished.get()) {
                return;
            }
            cancelFirstByteTimer(ctx);
            if (throwable != null) {
                onAttemptFailure(ctx, attemptId, throwable);
                return;
            }
            if (response == null) {
                onAttemptFailure(ctx, attemptId, new IllegalStateException("上游返回空响应"));
                return;
            }
            if (!response.isSuccess()) {
                onAttemptFailure(ctx, attemptId, new IllegalStateException(
                        response.getError() == null ? "上游返回失败响应" : response.getError()));
                return;
            }
            // 非流式没有上游响应头可抄，路由信息由网关自己补
            applyRouteHeaders(ctx);
            Responder.json(ctx.request, 200, completionJson(ctx, response));
            finish(ctx);
        });
    }

    /**
     * 流式：{@code ChatModel#chatStream} 只给文本增量，网关逐条包装成 OpenAI chunk。
     */
    private void startStream(final Ctx ctx, ChatModel model, final int attemptId) {
        ChatStreamListener listener = new ChatStreamListener() {
            @Override
            public void onStreamResponse(String content) {
                if (ctx.attemptId != attemptId) {
                    return;
                }
                writeDelta(ctx, "content", content);
            }

            @Override
            public void onReasoning(String content) {
                if (ctx.attemptId != attemptId) {
                    return;
                }
                writeDelta(ctx, "reasoning_content", content);
            }

            @Override
            public void onCompletion(ChatResponse response) {
                if (ctx.attemptId != attemptId) {
                    return;
                }
                finishStream(ctx, response);
            }

            @Override
            public void onError(Throwable throwable) {
                if (ctx.attemptId != attemptId) {
                    return;
                }
                onAttemptFailure(ctx, attemptId, throwable);
            }
        };

        scheduleFirstByteTimer(ctx, attemptId);
        model.chatStream(ctx.messages, null, listener).whenComplete((response, throwable) -> {
            if (ctx.attemptId != attemptId || ctx.finished.get()) {
                return;
            }
            cancelFirstByteTimer(ctx);
            if (throwable != null) {
                onAttemptFailure(ctx, attemptId, throwable);
                return;
            }
            // 正常路径下 onCompletion 已经收尾；这里兜住"没有终止标记但流已结束"的情况。
            finishStream(ctx, response);
        });
    }

    // ------------------------------------------------------------------ 首包超时

    /**
     * 阿里云 first-token-timeout 语义：候选开始调用后，若在时限内没有向客户端写出第一个字节
     * （流式）或拿到响应（非流式），视为本次尝试失败走降级。已提交响应头的不打断。
     */
    private void scheduleFirstByteTimer(final Ctx ctx, final int attemptId) {
        if (ctx.firstTokenTimeoutMs <= 0) {
            return;
        }
        final long timeoutMs = ctx.firstTokenTimeoutMs;
        ctx.firstByteTimer = FIRST_BYTE_TIMER.schedule(new Runnable() {
            @Override
            public void run() {
                if (ctx.attemptId == attemptId && !ctx.finished.get() && !ctx.committed) {
                    onAttemptFailure(ctx, attemptId,
                            new TimeoutException("首包超时(" + timeoutMs + "ms, " + ctx.provider + ")"));
                }
            }
        }, timeoutMs, TimeUnit.MILLISECONDS);
    }

    private static void cancelFirstByteTimer(Ctx ctx) {
        ScheduledFuture<?> timer = ctx.firstByteTimer;
        if (timer != null) {
            timer.cancel(false);
            ctx.firstByteTimer = null;
        }
    }

    /**
     * 一次候选失败：还没提交响应头就换下一个，否则按已提交处理。
     */
    private void onAttemptFailure(Ctx ctx, int attemptId, Throwable throwable) {
        if (ctx.attemptId != attemptId || ctx.finished.get()) {
            return;
        }
        String message = throwable.getMessage() == null ? throwable.toString() : throwable.getMessage();
        ctx.lastError = "上游失败(" + ctx.provider + "): " + message;
        LOGGER.debug("上游失败 api={} model={}: {}", ctx.api, ctx.model, message);

        if (!ctx.committed && ctx.index + 1 < ctx.decision.candidates().size()) {
            ctx.index++;
            attempt(ctx);
            return;
        }

        if (!ctx.committed) {
            Responder.error(ctx.request, 502, ctx.lastError, "upstream_error", "upstream_unavailable");
            finish(ctx);
            return;
        }

        // 已经向客户端输出过内容：改不了状态码，发一个错误事件再收流，SDK 能识别这是中断而不是正常结束
        if (ctx.finished.compareAndSet(false, true)) {
            writeRaw(ctx, SSE_DATA + errorJson(message) + SSE_END);
            writeRaw(ctx, SSE_DATA + "[DONE]" + SSE_END);
            detach(ctx);
            closeQuietly(ctx);
            finishFuture(ctx);
        }
    }

    // ------------------------------------------------------------------ 写回

    /**
     * 流式：每收到一个增量就提交响应头（首次）并写一条 chunk。
     */
    private void writeDelta(Ctx ctx, String field, String value) {
        if (ctx.finished.get() || value == null || value.isEmpty()) {
            return;
        }
        if (!ensureStreamCommitted(ctx)) {
            return;
        }
        cancelFirstByteTimer(ctx);
        JSONObject delta = new JSONObject();
        delta.put(field, value);
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", null);
        JSONArray choices = new JSONArray();
        choices.add(choice);

        JSONObject chunk = baseChunk(ctx);
        chunk.put("choices", choices);
        writeRaw(ctx, SSE_DATA + chunk.toJSONString() + SSE_END);
    }

    /**
     * 流式收尾：finish 帧 -> [DONE]。
     * <p>
     * 没有 usage 帧：feat-ai 的流式解析会丢掉 {@code choices: []} 的 usage 帧，网关这边拿不到（docs/09 §9.4）。
     */
    private void finishStream(Ctx ctx, ChatResponse response) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        cancelFirstByteTimer(ctx);
        if (!ensureStreamCommitted(ctx)) {
            detach(ctx);
            return;
        }
        if (response != null && !response.isSuccess()) {
            // 上游以 error 事件结束了流：没有可用的 finish_reason，直接发错误事件
            writeRaw(ctx, SSE_DATA + errorJson(response.getError()) + SSE_END);
            writeRaw(ctx, SSE_DATA + "[DONE]" + SSE_END);
            detach(ctx);
            closeQuietly(ctx);
            finishFuture(ctx);
            return;
        }

        boolean hasTools = response != null && response.getToolCalls() != null
                && !response.getToolCalls().isEmpty();
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("delta", new JSONObject());
        choice.put("finish_reason", hasTools ? "tool_calls" : "stop");
        JSONArray choices = new JSONArray();
        choices.add(choice);
        JSONObject chunk = baseChunk(ctx);
        chunk.put("choices", choices);
        writeRaw(ctx, SSE_DATA + chunk.toJSONString() + SSE_END);

        writeRaw(ctx, SSE_DATA + "[DONE]" + SSE_END);

        detach(ctx);
        closeQuietly(ctx);
        finishFuture(ctx);
    }

    private boolean ensureStreamCommitted(Ctx ctx) {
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
            out.setHeader("Content-Type", "text/event-stream;charset=utf-8");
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
        String trace = ctx.decision.describe();
        if (isAscii(trace)) {
            out.setHeader("X-Ferry-Route", trace);
        }
    }

    private boolean writeRaw(Ctx ctx, String text) {
        try {
            HttpResponse out = ctx.request.getResponse();
            out.write(text.getBytes(UTF8));
            out.getOutputStream().flush();
            return true;
        } catch (Throwable t) {
            onClientGone(ctx);
            return false;
        }
    }

    private static JSONObject baseChunk(Ctx ctx) {
        JSONObject chunk = new JSONObject();
        chunk.put("id", ctx.responseId);
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", ctx.created);
        chunk.put("model", ctx.candidate.upstreamModel());
        return chunk;
    }

    /**
     * {@link ChatResponse} 只有 content / reasoning / tool_calls / usage，
     * 缺 id / object / created / model / finish_reason，这里按 OpenAI 规范补齐。
     */
    private static String completionJson(Ctx ctx, ChatResponse response) {
        JSONObject message = new JSONObject();
        message.put("role", "assistant");
        message.put("content", response.getContent());
        if (response.getReasoningContent() != null) {
            message.put("reasoning_content", response.getReasoningContent());
        }
        boolean hasTools = response.getToolCalls() != null && !response.getToolCalls().isEmpty();
        if (hasTools) {
            JSONArray tools = new JSONArray();
            for (ToolCall call : response.getToolCalls()) {
                JSONObject function = new JSONObject();
                function.put("name", call.getName());
                function.put("arguments", call.getArguments());
                JSONObject tool = new JSONObject();
                tool.put("id", call.getId());
                tool.put("type", "function");
                tool.put("function", function);
                tools.add(tool);
            }
            message.put("tool_calls", tools);
        }

        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", hasTools ? "tool_calls" : "stop");
        JSONArray choices = new JSONArray();
        choices.add(choice);

        JSONObject out = new JSONObject();
        out.put("id", ctx.responseId);
        out.put("object", "chat.completion");
        out.put("created", ctx.created);
        out.put("model", ctx.candidate.upstreamModel());
        out.put("choices", choices);
        if (response.getUsage() != null) {
            out.put("usage", usageJson(response.getUsage()));
        }
        return out.toJSONString();
    }

    private static JSONObject usageJson(Usage usage) {
        JSONObject json = new JSONObject();
        json.put("prompt_tokens", usage.getPromptTokens());
        json.put("completion_tokens", usage.getCompletionTokens());
        json.put("total_tokens", usage.getTotalTokens());
        return json;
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
        cancelFirstByteTimer(ctx);
        detach(ctx);
        finishFuture(ctx);
    }

    /**
     * 客户端断开：停止写回。
     * <p>
     * {@code ChatModel} 没有暴露取消入口，所以上游还会把这次生成跑完——只能止损，
     * 不能省下上游的 token。要真正取消，需要 Feat 给 ChatModel 一个可取消句柄（docs/09 §9.4）。
     * <p>
     * 这里**故意不 finishFuture**：连接已经死了，feat 在 future 完成回调里还会走
     * keepConnection -> finishResponse -> 关闭已关闭的 writeBuffer，刷一屏 SEVERE。
     * 用户关页面是正常事件，不该在日志里长成故障的样子。
     */
    private void onClientGone(Ctx ctx) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        cancelFirstByteTimer(ctx);
        detach(ctx);
        LOGGER.debug("客户端断开，已停止写回 api={} model={} provider={}", ctx.api, ctx.model, ctx.provider);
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

    // ------------------------------------------------------------------ 请求解析

    /**
     * 客户端 {@code messages} -> feat-ai {@link Message}。
     * <p>
     * M1 只搬文本：字符串直接收，多模态数组里取 {@code type:text} 的段拼接。
     * {@code tool_calls} / {@code tool_call_id} / 图片段会被忽略——这是本期有意收窄的范围，
     * 不是"看起来支持其实丢了"：docs/09 §9.4 已把 Message 实体的缺口登记为 Feat 需求。
     */
    private static List<Message> toMessages(JSONArray array) {
        if (array == null || array.isEmpty()) {
            return Collections.emptyList();
        }
        List<Message> messages = new ArrayList<Message>(array.size());
        for (int i = 0; i < array.size(); i++) {
            JSONObject node = array.getJSONObject(i);
            if (node == null) {
                continue;
            }
            String content = textContent(node.get("content"));
            if (content == null) {
                continue;
            }
            String role = node.getString("role");
            if (Message.ROLE_SYSTEM.equals(role)) {
                messages.add(Message.ofSystem(content));
            } else if (Message.ROLE_ASSISTANT.equals(role)) {
                messages.add(Message.ofAssistant(content));
            } else {
                messages.add(Message.ofUser(content));
            }
        }
        return messages;
    }

    private static String textContent(Object content) {
        if (content instanceof String) {
            return (String) content;
        }
        if (content instanceof JSONArray) {
            JSONArray parts = (JSONArray) content;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.size(); i++) {
                JSONObject part = parts.getJSONObject(i);
                if (part != null && "text".equals(part.getString("type"))) {
                    String text = part.getString("text");
                    if (text != null) {
                        sb.append(text);
                    }
                }
            }
            return sb.length() == 0 ? null : sb.toString();
        }
        return null;
    }

    private byte[] readBody(HttpRequest request) throws IOException {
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

    /**
     * 一次请求的全部可变状态。所有回调都在 I/O 线程上跑，字段用 volatile 保护跨回调可见性。
     */
    private static final class Ctx {
        private final HttpRequest request;
        private final String api;
        private final int firstTokenTimeoutMs;
        private final String model;
        private final boolean stream;
        /**
         * 客户端消息，已转成 feat-ai 的实体
         */
        private final List<Message> messages;
        /**
         * 除 model / stream / messages 之外的上游参数
         */
        private final JSONObject extra;
        private final RouteDecision decision;
        private final CompletableFuture<Void> future;
        private final AtomicBoolean finished = new AtomicBoolean();
        /**
         * 响应 id 在整条流里必须一致，SDK 靠它把 chunk 归到同一个 completion
         */
        private final String responseId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "");
        private final long created = System.currentTimeMillis() / 1000L;

        private int index;
        /**
         * 候选序号。降级后自增，旧候选的迟到回调据此丢弃。
         */
        private volatile int attemptId;
        private volatile Candidate candidate;
        private volatile String provider;
        private volatile boolean committed;
        private volatile String lastError;
        /**
         * 首包超时计时器；到点或首字节已写就取消。
         */
        private volatile ScheduledFuture<?> firstByteTimer;

        private Ctx(HttpRequest request, String api, int firstTokenTimeoutMs, String model, boolean stream,
                    List<Message> messages, JSONObject extra, RouteDecision decision,
                    CompletableFuture<Void> future) {
            this.request = request;
            this.api = api;
            this.firstTokenTimeoutMs = firstTokenTimeoutMs;
            this.model = model;
            this.stream = stream;
            this.messages = messages;
            this.extra = extra;
            this.decision = decision;
            this.future = future;
        }
    }
}

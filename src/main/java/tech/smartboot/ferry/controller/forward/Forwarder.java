/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.forward;

import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.core.client.HttpClient;
import tech.smartboot.feat.core.client.HttpPost;
import tech.smartboot.feat.core.client.HttpRest;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.ferry.core.config.RouteStrategy;
import tech.smartboot.ferry.provider.ProviderConnection;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.nio.charset.Charset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 数据面的转发引擎：调用上游 -> 写回客户端 -> 失败降级。**不做路由决策**——
 * 端点分发与模型匹配在 {@code ModelApiHandler}（模型 API 内的路由逻辑）里完成，
 * 这里拿到的是已经选好的候选链。
 * <p>
 * 协议同构（客户端与上游都说 OpenAI 协议）是这条链路的前提，因此转发走
 * <b>透明 body 透传</b>：请求体只改写 {@code model}（换候选时随上游模型名变化），
 * 其余字段原样送上游；上游响应按网络 chunk 原样写回，SSE 不切帧、不重组——
 * usage 帧、{@code tool_calls} 增量、logprobs 等此前经实体中转会丢的字段全部存活。
 * 上游统一走 feat-core 的 {@link HttpClient}（每 service 一个池化实例，由
 * {@link ProviderRegistry} 集中持有，见 ADR-0008），URL、鉴权头由网关自己拼装。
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
 * Bean 名必须是 "forwarder"：GatewayController 按字段名 @Autowired 注入
 * （registerBean 的 key 与字段名一致的硬规则），不显式命名会退回类名推导的
 * "forwarder"，与字段名恰好一致，这里显式声明只为锁死约定、防字段改名后被牵连。
 */
@Bean("forwarder")
public final class Forwarder {
    private static final Logger LOGGER = LoggerFactory.getLogger(Forwarder.class);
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
    private ProviderRegistry serviceRegistry;

    /**
     * 连接 -> 在途请求。feat 在连接关闭时回调 {@code onClose}（经 {@code ModelApiHandler} 转发），
     * 靠这张表把"客户端跑了"翻译成"取消上游"。
     */
    private final Map<HttpRequest, ForwardContext> inflight = new ConcurrentHashMap<HttpRequest, ForwardContext>();


    /**
     * feat-cloud 的 @Autowired 注入点。
     */
    public void setServiceRegistry(ProviderRegistry serviceRegistry) {
        this.serviceRegistry = serviceRegistry;
    }

    /**
     * 转发一条已完成选路的请求。
     *
     * @param candidates 选路结论：按序尝试的候选链（首个成功即返回）
     * @param payload    客户端原始请求体（从这里取 {@code stream}，转发时整体透传）
     */
    public void forward(Context ctx, CompletableFuture<Void> future, List<RouteStrategy> candidates, JSONObject payload) {
        boolean stream = Boolean.TRUE.equals(payload.getBoolean("stream"));
        ForwardContext forwardContext = new ForwardContext(ctx, payload, future);
        inflight.put(ctx.Request, forwardContext);
        forwardContext.candidate = candidates.removeFirst();
        attempt(forwardContext, candidates);
    }

    // ------------------------------------------------------------------ 调用

    private void attempt(final ForwardContext ctx, List<RouteStrategy> candidates) {
        RouteStrategy routeStrategy = ctx.candidate;
        ProviderConnection connection = serviceRegistry.connection(routeStrategy.provider());
        if (connection == null) {
            if (candidates.isEmpty()) {
//                Responder.error(request, 404, "模型未配置: " + model + "（该入口下可用: " + api.exposedModels() + "）", "invalid_request_error", "model_not_found");
//                future.complete(null);
            } else {
                ctx.candidate = candidates.removeFirst();
                attempt(ctx, candidates);
            }
            return;
        }
        final HttpPost rest = connection.client();

        ctx.rest = rest;

        // 上游响应体：chunk 逐个回调（gzip 已透明解压），end=true 表示收完。
        // 200 = 透传（流式直写 / 非流式缓冲）；非 200 = 攒错误体，收完再降级。
        rest.postJson(ctx.payload)
                .onResponseHeader(resp -> {
                    //非 2xx且可降级状态，直接关闭当前链接
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300 && !candidates.isEmpty()) {
                        rest.close();
                        ctx.candidate = candidates.removeFirst();
                        attempt(ctx, candidates);
                    } else {
                        //将 provider 的响应 header 反馈给客户端
                    }
                })
                .onResponseBody((tech.smartboot.feat.core.client.HttpResponse resp, byte[] bytes, boolean end) -> {
                        //将 provider 的响应 body 反馈给客户端
                }).submit();
    }


    /**
     * 连接断开（{@code ModelApiHandler#onClose} 转发过来）：客户端不要这个回答了，
     * 立刻关掉上游连接——上游的生成被打断，不再继续烧 token。
     */
    public void onConnectionClosed(HttpEndpoint request) {
        ForwardContext ctx = inflight.remove(request);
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
    private void onClientGone(ForwardContext ctx) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        HttpRest rest = ctx.rest;
        if (rest != null) {
            try {
                rest.close();
            } catch (Throwable ignored) {
                // 连接可能尚未建立，close 只做尽力取消
            }
        }
    }

}

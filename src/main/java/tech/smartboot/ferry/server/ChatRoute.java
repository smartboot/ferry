/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.server;

import tech.smartboot.feat.cloud.AsyncBodyReadUpgrade;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.server.proxy.ChatProxy;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

/**
 * 数据面入口：{@code /*} 命中的都是它。
 * <p>
 * 之所以是一个 {@link RouterHandler} 而不是控制器里的普通方法：只有让这个实例成为
 * {@code serverHandler}，框架才会在连接断开时回调 {@link #onClose}——
 * 那是"客户端放弃 → 取消上游 → 停止计费"的唯一触发点（见 ADR-0002）。
 * <p>
 * 约束（Feat 2.4.3 的工厂方法语义）：控制器方法无参，返回的实例是所有连接共享的单例。
 * 所以这里只持有不可变依赖，任何按请求变化的状态都放在 {@link ChatProxy} 的 Ctx 里。
 */
public final class ChatRoute implements RouterHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(ChatRoute.class);

    /**
     * 超过这个大小不做异步缓冲，交给下游读体逻辑报 413。
     */
    private static final int MAX_ASYNC_BODY = 16 * 1024 * 1024;

    private final ChatProxy proxy;

    public ChatRoute(ChatProxy proxy) {
        this.proxy = proxy;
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
        throw new UnsupportedOperationException("数据面只走异步入口 handle(Context, CompletableFuture)");
    }

    @Override
    public void handle(Context ctx, CompletableFuture<Void> future) throws Throwable {
        HttpRequest request = ctx.Request;
        try {
            proxy.handle(request, future);
        } catch (Throwable t) {
            LOGGER.error("请求处理异常: {}", t.getMessage(), t);
            try {
                Responder.error(request, 500, "gateway internal error: " + t.getMessage(),
                        "server_error", "internal_error");
            } catch (Throwable ignored) {
                // 响应可能已经提交，这里只能忽略
            } finally {
                future.complete(null);
            }
        }
    }

    /**
     * 连接断开 = 调用方不要这个回答了，立刻取消上游。
     */
    @Override
    public void onClose(HttpEndpoint request) {
        proxy.onConnectionClose(request);
    }
}

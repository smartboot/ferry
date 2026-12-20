/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.dataplane;

import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.handler.HttpStaticResourceHandler;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.protocol.Responder;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

/**
 * 数据面路由表的兜底 handler：先看 {@code classpath:static} 有没有对应资源——前端
 * 管理台的构建产物打进 JAR 后由这里服务（单 JAR 交付形态），没有则回 404。
 * <p>
 * 数据面路由（base-path + 协议端点）永远优先于静态资源——管理台资源名与 {@code /v1/*}
 * 形态天然不重叠，但入口配置是用户数据，不能反过来让静态资源抢占数据面路径。
 * 用 Feat Core 的 {@link HttpStaticResourceHandler}（classpath 分支）：内容类型、
 * gzip 协商、路径穿越防护都是它的职责，这里只做存在性探测与委托。
 */
final class StaticAssetsHandler implements RouterHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(StaticAssetsHandler.class);

    private final HttpStaticResourceHandler staticHandler = new HttpStaticResourceHandler(
            opt -> opt.baseDir("classpath:static"));

    @Override
    public void onHeaderComplete(HttpEndpoint request) throws IOException {
        if (!serveStatic(request)) {
            Responder.error(request, 404, "unknown path: " + request.getRequestURI(),
                    "invalid_request_error", "not_found");
        }
    }

    @Override
    public void handle(Context ctx) {
    }

    @Override
    public void handle(Context ctx, CompletableFuture<Void> future) {
        future.complete(null);
    }

    @Override
    public void onClose(HttpEndpoint request) {
    }

    /**
     * 命中静态资源时开始响应并返回 true。只接受 GET/HEAD（静态语义）。
     * 探测与 {@code HttpStaticResourceHandler#handleClassPath} 同一口径：
     * 它的 classPath 是 "static"（无斜杠），拼接收<b>带前导斜杠的 URI</b>；
     * "/" 回落 index.html、无扩展名回落 .html。
     */
    private boolean serveStatic(HttpEndpoint request) {
        String method = request.getMethod();
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            return false;
        }
        String uri = request.getRequestURI();
        if (uri.indexOf("..") >= 0) {
            // 穿越形态直接按数据面 404 处理（handleClassPath 也会拦，这里省一次委托）
            return false;
        }
        if (uri.isEmpty() || "/".equals(uri)) {
            // 根路径映射到入口页；不能把 "/" 原样交给 handleClassPath——
            // jar 里 "static/" 目录本身是个可命中资源，会以 0 字节 octet-stream 落盘
            uri = "/index.html";
        }
        ClassLoader loader = HttpStaticResourceHandler.class.getClassLoader();
        if (loader.getResource("static" + uri) == null) {
            String fallback = uri.lastIndexOf('.') <= uri.lastIndexOf('/')
                    ? "static" + uri + ".html" : null;
            if (fallback == null || loader.getResource(fallback) == null) {
                return false;
            }
        }
        // index.html 必须每次回源校验（hash 化的 assets 可以永久缓存）
        if (uri.endsWith("index.html")) {
            request.getResponse().setHeader("Cache-Control", "no-cache, must-revalidate");
        }
        try {
            staticHandler.handleClassPath(request, new CompletableFuture<Void>(), uri);
            return true;
        } catch (Throwable error) {
            // 静态服务失败回退 404：管理台是旁路，不拖垮数据面错误语义
            LOGGER.warn("静态资源响应失败（回退 404）: " + error);
            return false;
        }
    }
}

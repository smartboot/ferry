/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.proxy;

import tech.smartboot.feat.core.client.HttpRest;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.ferry.core.config.RouteStrategy;
import com.alibaba.fastjson2.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一次代理请求的全部可变状态。所有回调都在 I/O 线程上跑，字段用 volatile 保护跨回调可见性。
 * 字段为包内可见，仅供 {@link ChatProxy} 直接读写。
 */
public final class ProxyContext {
    final HttpRequest request;
    /**
     * 选路结论：按序尝试的候选链（不可变，{@code ApiRoute#decide} 的返回值）
     */
    final List<RouteStrategy> candidates;
    /**
     * 客户端原始请求体，每个候选克隆后改写 model 转发
     */
    final JSONObject payload;
    /**
     * 客户端是否要流式响应（决定上游响应是逐 chunk 透传还是缓冲）
     */
    final boolean stream;
    final CompletableFuture<Void> future;
    final AtomicBoolean finished = new AtomicBoolean();
    /**
     * 非流式响应的缓冲区（读完才提交，期间仍可降级）
     */
    final ByteArrayOutputStream buffer = new ByteArrayOutputStream(1024);
    /**
     * 非 200 响应的错误体累积（提取 error.message 用）
     */
    final StringBuilder errorBody = new StringBuilder(256);
    /**
     * 当前候选的未完成上游请求，断连时 close 它以取消上游
     */
    volatile HttpRest rest;
    volatile RouteStrategy candidate;
    volatile boolean committed;
    volatile String lastError;

    public ProxyContext(HttpRequest request, List<RouteStrategy> candidates, JSONObject payload, boolean stream, CompletableFuture<Void> future) {
        this.request = request;
        this.candidates = candidates;
        this.payload = payload;
        this.stream = stream;
        this.future = future;
    }
}

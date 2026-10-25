/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.forward;

import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.core.client.HttpRest;
import tech.smartboot.feat.router.Context;
import tech.smartboot.ferry.core.config.RouteStrategy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一次代理请求的全部可变状态。所有回调都在 I/O 线程上跑，字段用 volatile 保护跨回调可见性。
 * 字段为包内可见，仅供 {@link Forwarder} 直接读写。
 */
public final class ForwardContext {
    final Context ctx;
    /**
     * 客户端原始请求体，每个候选克隆后改写 model 转发
     */
    final JSONObject payload;
    final CompletableFuture<Void> future;
    final AtomicBoolean finished = new AtomicBoolean();
    /**
     * 当前候选的未完成上游请求，断连时 close 它以取消上游
     */
    volatile HttpRest rest;
    volatile RouteStrategy candidate;

    public ForwardContext(Context ctx, JSONObject payload, CompletableFuture<Void> future) {
        this.ctx = ctx;
        this.payload = payload;
        this.future = future;
    }
}

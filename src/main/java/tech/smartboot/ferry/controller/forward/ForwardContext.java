/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.controller.forward;

import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.core.client.HttpRest;
import tech.smartboot.feat.core.server.HttpRequest;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mutable state belonging to exactly one downstream request.
 */
public final class ForwardContext {
    final HttpRequest request;
    final JSONObject payload;
    final CompletableFuture<Void> future;
    final AtomicBoolean finished = new AtomicBoolean();
    private final AtomicInteger generation = new AtomicInteger();
    volatile HttpRest rest;
    volatile boolean responseStarted;

    public ForwardContext(HttpRequest request, JSONObject payload, CompletableFuture<Void> future) {
        this.request = request;
        this.payload = payload;
        this.future = future;
    }

    int nextGeneration() {
        responseStarted = false;
        return generation.incrementAndGet();
    }

    synchronized boolean attachRest(int value, HttpRest activeRest) {
        if (!isCurrent(value)) {
            return false;
        }
        rest = activeRest;
        return true;
    }

    synchronized HttpRest cancel() {
        if (!finished.compareAndSet(false, true)) {
            return null;
        }
        return rest;
    }

    boolean isCurrent(int value) {
        return generation.get() == value && !finished.get();
    }
}

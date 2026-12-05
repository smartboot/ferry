/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.provider;

import tech.smartboot.feat.core.client.HttpClient;
import tech.smartboot.feat.core.client.HttpPost;
import tech.smartboot.feat.core.common.FeatUtils;
import tech.smartboot.ferry.core.config.ServiceConfig;

import java.nio.channels.AsynchronousChannelGroup;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A provider's immutable configuration paired with its pooled HTTP clients.
 * One client per OpenAI-compatible endpoint (connection pools are per URL)，
 * created eagerly so an endpoint that first appears at request time can't
 * surprise us with a lazy-init race.
 */
public final class ProviderConnection {
    /**
     * 上游端点（相对 base-url）。三个端点共用一套连接配置（超时/并发上限），
     * 各自持有独立连接池。
     */
    public static final String EP_CHAT_COMPLETIONS = "/chat/completions";
    public static final String EP_COMPLETIONS = "/completions";
    public static final String EP_EMBEDDINGS = "/embeddings";
    private static final String[] ENDPOINTS = {
            EP_CHAT_COMPLETIONS, EP_COMPLETIONS, EP_EMBEDDINGS
    };

    private final ServiceConfig service;
    private final Map<String, HttpClient> clients;

    ProviderConnection(ServiceConfig service, AsynchronousChannelGroup group) {
        this.service = service;
        Map<String, HttpClient> created = new LinkedHashMap<String, HttpClient>();
        for (String endpoint : ENDPOINTS) {
            HttpClient client = new HttpClient(service.baseUrl() + endpoint);
            client.options().group(group);
            client.options().connectTimeout(Math.min(service.timeoutMs(), 5000));
            client.options().idleTimeout(service.timeoutMs());
            client.options().maxConnections(service.maxConcurrency());
            created.put(endpoint, client);
        }
        this.clients = Collections.unmodifiableMap(created);
    }

    /**
     * Creates a POST request for the given endpoint. Request-specific headers
     * and body are added by the execution layer.
     */
    public HttpPost client(String endpoint) {
        HttpClient client = clients.get(endpoint);
        if (client == null) {
            throw new IllegalArgumentException("unknown provider endpoint: " + endpoint);
        }
        return client.post().header(header -> {
            if (FeatUtils.isNotBlank(service.apiKey())) {
                header.set("Authorization", "Bearer " + service.apiKey());
            }
        });
    }

    public ServiceConfig service() {
        return service;
    }

    public void close() {
        for (HttpClient client : clients.values()) {
            client.close();
        }
    }
}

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

/**
 * A provider's immutable configuration paired with its pooled HTTP client.
 * The client is dedicated to the OpenAI-compatible chat-completions endpoint.
 */
public final class ProviderConnection {
    private final ServiceConfig service;
    private final HttpClient client;

    ProviderConnection(ServiceConfig service, AsynchronousChannelGroup group) {
        this.service = service;
        String endpoint = service.baseUrl() + "/chat/completions";
        HttpClient created = new HttpClient(endpoint);
        created.options().group(group);
        created.options().connectTimeout(Math.min(service.timeoutMs(), 5000));
        created.options().idleTimeout(service.timeoutMs());
        created.options().maxConnections(service.maxConcurrency());
        this.client = created;
    }

    /**
     * Creates a POST request for the configured chat-completions endpoint.
     * Request-specific headers and body are added by the execution layer.
     */
    public HttpPost client() {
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
        client.close();
    }
}

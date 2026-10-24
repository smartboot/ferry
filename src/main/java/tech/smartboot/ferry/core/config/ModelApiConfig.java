/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 一个模型 API（对标阿里云 Model API）：客户端的调用入口。
 * <p>
 * 路由 URL = {@code basePath + 协议默认路由}，例如 openai 协议、{@code base-path: /} 时
 * 入口是 {@code /v1/chat/completions}；{@code base-path: /internal} 时是
 * {@code /internal/v1/chat/completions}。同一"域名 + base-path + 路径"只能归属一个
 * 模型 API（阿里云"路径唯一性"），base-path 在配置加载时去重校验。
 * <p>
 * M1 的路由逻辑只有一条：请求体 {@code model} 与 {@code models[].name} 精确匹配，
 * 命中条目的变体池按权重分流、失败自动切换；池子全挂走 {@code fallback}。
 */
public final class ModelApiConfig {
    /**
     * base-path 的规范化形式：{@code "/"} 归一成空串（前缀匹配时零特殊分支），
     * 其余去掉尾部斜杠。
     */
    private final String basePath;
    private final String name;
    private final String protocol;
    /**
     * 首包超时（毫秒）：流式第一个字节的最大等待，超时视为本次尝试失败走降级。
     * 0 = 不启用。阿里云同款语义。
     */
    private final int firstTokenTimeoutMs;
    /**
     * 消费者 apiKey 白名单。空 = 该入口不鉴权（M1 默认）；非空则请求必须携带
     * {@code Authorization: Bearer <key>} 且命中其中之一。校验在头阶段完成（见
     * {@code ApiRoute#onHeaderComplete}），不合法的请求连 body 都不收。
     */
    private final List<String> apiKeys;
    private final List<ModelConfig> models;
    private final List<FallbackConfig> fallback;

    public ModelApiConfig(String name, String protocol, String basePath, int firstTokenTimeoutMs,
                          List<String> apiKeys, List<ModelConfig> models, List<FallbackConfig> fallback) {
        this.name = name;
        this.protocol = protocol;
        this.basePath = normalize(basePath);
        this.firstTokenTimeoutMs = firstTokenTimeoutMs;
        this.apiKeys = Collections.unmodifiableList(new ArrayList<String>(apiKeys));
        this.models = Collections.unmodifiableList(new ArrayList<ModelConfig>(models));
        this.fallback = Collections.unmodifiableList(new ArrayList<FallbackConfig>(fallback));
    }

    /**
     * {@code "/"} -> {@code ""}，{@code "/internal/"} -> {@code "/internal"}。
     */
    static String normalize(String basePath) {
        if (basePath == null || basePath.isEmpty() || "/".equals(basePath)) {
            return "";
        }
        String v = basePath.trim();
        while (v.length() > 1 && v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }

    /**
     * 去掉 base-path 前缀后的端点路径（如 {@code /v1/chat/completions}）；
     * 不是本入口的 URI 返回 null。路由注册在装配期完成（见 {@code Routes}），
     * 数据面拿到 {@code api} 时路径必然属于它。
     */
    public String strip(String uri) {
        if (basePath.isEmpty()) {
            return uri;
        }
        if (!uri.startsWith(basePath)) {
            return null;
        }
        return uri.substring(basePath.length());
    }

    public String name() {
        return name;
    }

    public String protocol() {
        return protocol;
    }

    /**
     * 规范化后的 base-path；空串表示根入口 {@code /}。
     */
    public String basePath() {
        return basePath;
    }

    public int firstTokenTimeoutMs() {
        return firstTokenTimeoutMs;
    }

    /**
     * 该入口是否启用消费者鉴权：配置了至少一个 apiKey 即启用。
     */
    public boolean authEnabled() {
        return !apiKeys.isEmpty();
    }

    /**
     * 允许调用本入口的消费者 apiKey 列表（配置原值，比较时做常量时间处理）。
     */
    public List<String> apiKeys() {
        return apiKeys;
    }

    public ModelConfig model(String name) {
        for (ModelConfig model : models) {
            if (model.name().equals(name)) {
                return model;
            }
        }
        return null;
    }

    public List<ModelConfig> models() {
        return models;
    }

    public List<FallbackConfig> fallback() {
        return fallback;
    }

    /**
     * {@code GET {base-path}/v1/models} 的返回内容：这个入口下客户端可用的模型名。
     */
    public Set<String> exposedModels() {
        Set<String> names = new LinkedHashSet<String>();
        for (ModelConfig model : models) {
            names.add(model.name());
        }
        return names;
    }

    public String modelsJson() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"object\":\"list\",\"data\":[");
        boolean first = true;
        for (String model : exposedModels()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"id\":\"").append(model)
                    .append("\",\"object\":\"model\",\"owned_by\":\"ferry\"}");
        }
        sb.append("]}");
        return sb.toString();
    }

    @Override
    public String toString() {
        return name + '[' + (basePath.isEmpty() ? "/" : basePath) + ']';
    }
}

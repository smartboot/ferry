/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.config;

import com.alibaba.fastjson2.JSON;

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
 * {@code protocol} 是<b>客户端入口协议</b>（openai / anthropic），决定端点集合与响应形状；
 * 与上游协议（{@link UpstreamConfig#protocol()}）是两个维度：同协议字节透传，
 * 跨协议由网关做语义转换。
 * <p>
 * 路由逻辑只有一条：请求体 {@code model} 与 {@code models[].name} 精确匹配，
 * 命中条目的变体池按权重分流、失败自动切换；池子全挂走 {@code fallback}。
 * 消费者鉴权（{@code apiKeys}）作用在这个入口上。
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
     * 消费者鉴权开关（显式值）。
     * <p>
     * YAML 语义：配置了至少一个 api-key 即启用（派生，{@code ConfigLoader} 负责折算）；
     * DB 语义：读 model_apis.auth_enabled 列，开而不配 key = fail-closed（对标阿里云
     * "开启消费者认证后未配置授权关系将无法访问"）。鉴权裁决见
     * {@code ApiKeyAuthorizer#authorize}（DataPlaneController 头阶段调用）。
     */
    private final boolean authEnabled;
    /**
     * 消费者 apiKey 白名单。YAML 解析路径（种子导入）为配置原值；
     * DB 模式不使用（逐请求按 sha-256 查 api_keys，实时生效——见 {@code ApiKeyAuthorizer}）。
     * 校验在头阶段完成（见 {@code DataPlaneController#apiHeaderComplete}），不合法的请求连 body 都不收。
     */
    private final List<String> apiKeys;
    private final List<ModelConfig> models;
    private final List<FallbackConfig> fallback;

    public ModelApiConfig(String name, String protocol, String basePath, boolean authEnabled,
                          List<String> apiKeys, List<ModelConfig> models, List<FallbackConfig> fallback) {
        this.name = name;
        this.protocol = protocol;
        this.basePath = normalize(basePath);
        this.authEnabled = authEnabled;
        this.apiKeys = Collections.unmodifiableList(new ArrayList<String>(apiKeys));
        this.models = Collections.unmodifiableList(new ArrayList<ModelConfig>(models));
        this.fallback = Collections.unmodifiableList(new ArrayList<FallbackConfig>(fallback));
    }

    /**
     * {@code "/"} -> {@code ""}，{@code "/internal/"} -> {@code "/internal"}。
     * <p>
     * public 供 DB 管理端（{@code ModelApiController}）落库前复用，保证 DB 值与 YAML 值同一规范化口径。
     */
    public static String normalize(String basePath) {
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

    /**
     * 该入口是否启用消费者鉴权（显式值，见字段注释）。
     */
    public boolean authEnabled() {
        return authEnabled;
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
            sb.append("{\"id\":").append(JSON.toJSONString(model))
                    .append(",\"object\":\"model\",\"owned_by\":\"ferry\"}");
        }
        sb.append("]}");
        return sb.toString();
    }

    /**
     * {@code GET {base-path}/v1/models} 的 Anthropic 形状返回：这个入口下客户端可用的模型名。
     *
     * @param loadedAtMillis 当前路由代表的载入时刻——模型目录本身没有创建时间元数据，
     *                       用"这份列表开始被服务的时间"做诚实值；热更新换代即刷新，
     *                       客户端可借此感知列表变更
     */
    public String anthropicModelsJson(long loadedAtMillis) {
        String createdAt = java.time.Instant.ofEpochMilli(loadedAtMillis).toString();
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"data\":[");
        String firstId = null;
        String lastId = null;
        boolean first = true;
        for (String model : exposedModels()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            if (firstId == null) {
                firstId = model;
            }
            lastId = model;
            sb.append("{\"id\":").append(JSON.toJSONString(model))
                    .append(",\"type\":\"model\",\"display_name\":").append(JSON.toJSONString(model))
                    .append(",\"created_at\":").append(JSON.toJSONString(createdAt));
            sb.append('}');
        }
        sb.append("],\"has_more\":false")
                .append(",\"first_id\":").append(JSON.toJSONString(firstId))
                .append(",\"last_id\":").append(JSON.toJSONString(lastId))
                .append("}");
        return sb.toString();
    }

    @Override
    public String toString() {
        return name + '[' + (basePath.isEmpty() ? "/" : basePath) + ']';
    }
}

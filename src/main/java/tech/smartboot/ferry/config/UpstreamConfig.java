/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.config;

/**
 * 一个上游服务（对标阿里云 AI 网关的"创建服务"）。不可变对象：
 * 只描述"怎么连"，不持有任何连接。提供哪些模型、什么权重由模型 API 的
 * 变体声明（{@link RouteStrategy}），服务自己不声明模型清单。
 */
public final class UpstreamConfig {
    /** 网关保留的服务名：用量统计里"一个候选都没连上"的归因行，禁止真实服务使用。 */
    public static final String RESERVED_NAME = "-";
    private final String name;
    private final String protocol;
    /**
     * 上游根地址，必须写到 {@code /chat/completions} 之前那一层，例如
     * {@code https://api.deepseek.com/v1} 或 {@code https://dashscope.aliyuncs.com/compatible-mode/v1}。
     * 数据面（{@code DataPlaneController}）会在它后面直接拼端点路径。
     */
    private final String baseUrl;
    private final String apiKey;
    private final int timeoutMs;
    private final int maxConcurrency;

    public UpstreamConfig(String name, String protocol, String baseUrl, String apiKey,
                         int timeoutMs, int maxConcurrency) {
        this.name = name;
        this.protocol = protocol;
        this.baseUrl = trimTrailingSlash(baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey;
        this.timeoutMs = timeoutMs;
        this.maxConcurrency = maxConcurrency;
    }

    private static String trimTrailingSlash(String url) {
        if (url == null) {
            return "";
        }
        String v = url.trim();
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }

    public String name() {
        return name;
    }

    public String protocol() {
        return protocol;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public String apiKey() {
        return apiKey;
    }

    public int timeoutMs() {
        return timeoutMs;
    }

    public int maxConcurrency() {
        return maxConcurrency;
    }

    @Override
    public String toString() {
        return name;
    }
}

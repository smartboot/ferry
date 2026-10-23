/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

/**
 * 一个上游模型服务商（对标阿里云 AI 网关的"服务"）。不可变对象：
 * 只描述"怎么连"，不持有任何连接。提供哪些模型、什么价格由模型条目的变体声明
 * （{@link VariantConfig}），provider 自己不再声明模型清单。
 */
public final class ProviderConfig {
    private final String name;
    private final String spec;
    /**
     * 上游根地址，必须写到 {@code /chat/completions} 之前那一层，例如
     * {@code https://api.deepseek.com/v1} 或 {@code https://dashscope.aliyuncs.com/compatible-mode/v1}。
     * feat-ai 的 Provider 会在它后面直接拼端点路径。
     */
    private final String baseUrl;
    private final String apiKey;
    private final int timeoutMs;
    private final int maxConcurrency;

    public ProviderConfig(String name, String spec, String baseUrl, String apiKey,
                          int timeoutMs, int maxConcurrency) {
        this.name = name;
        this.spec = spec;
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

    public String spec() {
        return spec;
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

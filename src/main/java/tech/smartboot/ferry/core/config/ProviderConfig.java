/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

import java.util.Collections;
import java.util.List;

/**
 * 一个上游模型服务商。不可变对象：只描述"怎么连、有什么模型、多少钱"，不持有任何连接。
 * <p>
 * 价格单位是「元 / 百万 token」，与 conf/ferry.yaml 的注释一致。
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
    private final List<String> models;
    private final int weight;
    private final double priceInput;
    private final double priceOutput;
    private final int timeoutMs;
    private final int maxConcurrency;

    public ProviderConfig(String name, String spec, String baseUrl, String apiKey, List<String> models,
                          int weight, double priceInput, double priceOutput, int timeoutMs, int maxConcurrency) {
        this.name = name;
        this.spec = spec;
        this.baseUrl = trimTrailingSlash(baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey;
        this.models = Collections.unmodifiableList(models);
        this.weight = weight;
        this.priceInput = priceInput;
        this.priceOutput = priceOutput;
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

    public List<String> models() {
        return models;
    }

    public boolean supports(String model) {
        return models.contains(model);
    }

    public int weight() {
        return weight;
    }

    public double priceInput() {
        return priceInput;
    }

    public double priceOutput() {
        return priceOutput;
    }

    /**
     * cost-first 的排序键。真实成本还要乘预估 token，但网关在选路阶段拿不到精确 token，
     * 用"输入+输出单价之和"作为代理指标，量级正确且稳定。
     */
    public double priceScore() {
        return priceInput + priceOutput;
    }

    public int timeoutMs() {
        return timeoutMs;
    }

    public int maxConcurrency() {
        return maxConcurrency;
    }

    public String authValue() {
        return apiKey.isEmpty() ? "" : "Bearer " + apiKey;
    }

    /**
     * 连接池复用标识：只有这些项完全一致，才能共用同一组上游连接。
     */
    public String fingerprint() {
        return name + '|' + baseUrl + '|' + maxConcurrency + '|' + timeoutMs + '|' + apiKey.hashCode();
    }

    @Override
    public String toString() {
        return name;
    }
}

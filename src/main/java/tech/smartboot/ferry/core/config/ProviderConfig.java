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
    private final String baseUrl;
    /**
     * base-url 里的路径部分，例如 {@code https://dashscope.aliyuncs.com/compatible-mode/v1}
     * 的 {@code /compatible-mode/v1}。上游请求必须带上它，否则国内厂商的兼容端点直接 404。
     */
    private final String basePath;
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
        this.basePath = parsePath(this.baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey;
        this.models = Collections.unmodifiableList(models);
        this.weight = weight;
        this.priceInput = priceInput;
        this.priceOutput = priceOutput;
        this.timeoutMs = timeoutMs;
        this.maxConcurrency = maxConcurrency;
    }

    private static String parsePath(String url) {
        int schema = url.indexOf("://");
        if (schema < 0) {
            return "";
        }
        int slash = url.indexOf('/', schema + 3);
        return slash < 0 ? "" : url.substring(slash);
    }

    /**
     * 把客户端的 {@code /v1/...} 路径翻译成这个 provider 的真实路径。
     * <p>
     * feat 的 {@code HttpClient#post(uri)} 只用 base-url 的 host 和 port，路径会被丢掉，
     * 所以这里显式拼接：
     * <ul>
     *   <li>base-url 只有 host：原样透传，{@code /v1/chat/completions} 不动（vLLM 这类按 /v1 提供）；</li>
     *   <li>base-url 带路径：用它的路径替换掉 {@code /v1} 前缀
     *       （{@code /compatible-mode/v1} + {@code /chat/completions}）。</li>
     * </ul>
     */
    public String resolvePath(String requestPath) {
        if (basePath.isEmpty()) {
            return requestPath;
        }
        String suffix = requestPath.startsWith("/v1/") ? requestPath.substring(3) : requestPath;
        return basePath + suffix;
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

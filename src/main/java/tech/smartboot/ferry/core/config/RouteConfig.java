/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 一条路由规则：把"什么样的请求"匹配到"哪个模型 / 哪套策略 / 哪条降级链"。
 * <p>
 * 匹配维度只有两个，这是刻意的：路径 + 指定 header。
 * 再加维度（method、query、权重表达式）会让"为什么这个请求走了这条路由"变成排障难题。
 */
public final class RouteConfig {
    private final String name;
    private final String path;
    private final Map<String, String> headers;
    /**
     * 请求体的 {@code model} 必须等于它才命中；为空表示"不限模型"。
     * <p>
     * 没有这个维度，一条 {@code path: /v1/chat/completions} 的默认路由会把
     * "具体模型名直连"（docs/05 §5.1）也一起吞掉——客户端明明写了 {@code deepseek-chat}，
     * 却被改写成 {@code auto}，这种静默改写比报错难查得多。
     */
    private final String matchModel;
    private final String model;
    private final String strategy;
    private final List<String> fallback;

    public RouteConfig(String name, String path, Map<String, String> headers, String matchModel,
                       String model, String strategy, List<String> fallback) {
        this.name = name;
        this.path = path;
        this.headers = Collections.unmodifiableMap(headers);
        this.matchModel = matchModel == null ? "" : matchModel;
        this.model = model;
        this.strategy = strategy;
        this.fallback = Collections.unmodifiableList(fallback);
    }

    public String name() {
        return name;
    }

    public String path() {
        return path;
    }

    public Map<String, String> headers() {
        return headers;
    }

    /**
     * 命中条件里的模型名，空串表示不限。
     */
    public String matchModel() {
        return matchModel;
    }

    /**
     * 命中后要使用的模型：既可以是具体模型名（qwen-turbo），也可以是语义别名（auto / fast / cheap / strong）。
     */
    public String model() {
        return model;
    }

    public String strategy() {
        return strategy;
    }

    /**
     * 降级时依次尝试的 provider 名，最多 3 跳（见 docs/05 §5.4）。
     */
    public List<String> fallback() {
        return fallback;
    }

    @Override
    public String toString() {
        return name + '[' + path + ']';
    }
}

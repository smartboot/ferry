/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.route;

import tech.smartboot.ferry.core.config.RouteConfig;

import java.util.Collections;
import java.util.List;

/**
 * 一次选路的完整结论。带上"为什么这么选"的信息，
 * 既能写进 {@code X-Ferry-Route} 响应头，也能在排障时直接看日志。
 */
public final class RouteDecision {
    private final RouteConfig route;
    private final String requestedModel;
    private final String targetModel;
    private final String strategy;
    private final List<Candidate> candidates;

    RouteDecision(RouteConfig route, String requestedModel, String targetModel,
                  String strategy, List<Candidate> candidates) {
        this.route = route;
        this.requestedModel = requestedModel;
        this.targetModel = targetModel;
        this.strategy = strategy;
        this.candidates = Collections.unmodifiableList(candidates);
    }

    public RouteConfig route() {
        return route;
    }

    public String routeName() {
        return route == null ? "direct" : route.name();
    }

    public String requestedModel() {
        return requestedModel;
    }

    /**
     * 别名解析后的目标：可能是具体模型名，也可能是 auto 这类语义别名。
     */
    public String targetModel() {
        return targetModel;
    }

    public String strategy() {
        return strategy;
    }

    public List<Candidate> candidates() {
        return candidates;
    }

    public boolean isEmpty() {
        return candidates.isEmpty();
    }

    /**
     * 形如 {@code route=default strategy=cost-first alias=auto chain=qwen/qwen-plus>deepseek/deepseek-chat}，
     * 前 3 跳足够定位问题，不把整条链塞进响应头。
     */
    public String describe() {
        StringBuilder sb = new StringBuilder(96);
        sb.append("route=").append(routeName())
                .append(" strategy=").append(strategy)
                .append(" target=").append(targetModel)
                .append(" chain=");
        int limit = Math.min(candidates.size(), 3);
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append('>');
            }
            sb.append(candidates.get(i));
        }
        return sb.toString();
    }
}

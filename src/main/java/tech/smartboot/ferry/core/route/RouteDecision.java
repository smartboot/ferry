/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.route;

import java.util.Collections;
import java.util.List;

/**
 * 一次选路的完整结论。带上"为什么这么选"的信息，
 * 既能写进 {@code X-Ferry-Route} 响应头，也能在排障时直接看日志。
 */
public final class RouteDecision {
    private final String model;
    private final String strategy;
    private final List<Candidate> candidates;

    RouteDecision(String model, String strategy, List<Candidate> candidates) {
        this.model = model;
        this.strategy = strategy;
        this.candidates = Collections.unmodifiableList(candidates);
    }

    /**
     * 客户端请求的模型名（模型条目名）。
     */
    public String model() {
        return model;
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
     * 形如 {@code model=qwen-plus strategy=weight chain=qwen/qwen-plus>deepseek/deepseek-chat}，
     * 前 3 跳足够定位问题，不把整条链塞进响应头。
     */
    public String describe() {
        StringBuilder sb = new StringBuilder(96);
        sb.append("model=").append(model)
                .append(" strategy=").append(strategy)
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

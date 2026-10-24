/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.route;

import tech.smartboot.ferry.core.config.FallbackConfig;
import tech.smartboot.ferry.core.config.ModelApiConfig;
import tech.smartboot.ferry.core.config.ModelConfig;
import tech.smartboot.ferry.core.config.VariantConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 模型路由：模型 API + 请求体 {@code model} -> 一串有序候选。
 * <p>
 * 分成三步，顺序不能换：
 * <ol>
 *   <li><b>解析模型条目</b>：{@code model} 与 {@code models[].name} 精确匹配；
 *       没有声明的名字回 404，不静默改路——客户端写错模型名比 404 难查得多；</li>
 *   <li><b>展开变体池</b>：每个变体（服务 × 上游模型名 × 权重）都是一个候选；</li>
 *   <li><b>按权重选主、按权重排降级序</b>，再把模型 API 的 {@code fallback}
 *       逐条解析追加到链尾（最多 3 跳）。</li>
 * </ol>
 * 这里只做决策，不发请求：{@link #decide} 是纯函数，因此选路逻辑可以完全脱离网络单测。
 * 按观测指标选优（latency-first）属 M2，见 docs/05 §5.4。
 */
public final class ModelRouter {
    private static final int MAX_FALLBACK = 3;

    /**
     * @param api           请求 URI 命中的模型 API（入口已由 base-path 匹配确定）
     * @param requestModel 客户端请求体里的 model
     */
    public RouteDecision decide(ModelApiConfig api, String requestModel) {
        ModelConfig model = api.model(requestModel);
        if (model == null) {
            return new RouteDecision(api.name(), requestModel, Collections.<Candidate>emptyList());
        }

        List<Candidate> candidates = new ArrayList<Candidate>();
        for (VariantConfig variant : model.variants()) {
            candidates.add(new Candidate(variant.service(), variant.upstreamModel(), variant.weight()));
        }

        // 主选按权重加权随机；其余按权重降序，就是降级次序
        Candidate primary = pickByWeight(candidates);
        candidates.remove(primary);
        Collections.sort(candidates, new Comparator<Candidate>() {
            @Override
            public int compare(Candidate a, Candidate b) {
                return Integer.compare(b.weight(), a.weight());
            }
        });
        candidates.add(0, primary);

        // fallback 是"用户显式声明的兜底"：逐条解析，追加在变体池之后；同一个候选只出现一次。
        // fallback 的 model 省略时沿用客户端请求的模型名（与变体的省略语义一致）。
        if (!api.fallback().isEmpty()) {
            Set<String> seen = new HashSet<String>();
            for (Candidate c : candidates) {
                seen.add(c.key());
            }
            int hops = 0;
            for (FallbackConfig fallback : api.fallback()) {
                if (hops >= MAX_FALLBACK) {
                    break;
                }
                String upstreamModel = fallback.model().isEmpty() ? requestModel : fallback.model();
                Candidate c = new Candidate(fallback.service(), upstreamModel, 0);
                if (seen.add(c.key())) {
                    candidates.add(c);
                    hops++;
                }
            }
        }
        return new RouteDecision(api.name(), requestModel, candidates);
    }

    private static Candidate pickByWeight(List<Candidate> candidates) {
        int total = 0;
        for (Candidate c : candidates) {
            total += Math.max(0, c.weight());
        }
        if (total <= 0) {
            return candidates.get(0);
        }
        int hit = ThreadLocalRandom.current().nextInt(total);
        for (Candidate c : candidates) {
            hit -= Math.max(0, c.weight());
            if (hit < 0) {
                return c;
            }
        }
        return candidates.get(0);
    }
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.route;

import tech.smartboot.ferry.core.config.ConfigStore;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.core.config.ModelConfig;
import tech.smartboot.ferry.core.config.VariantConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 模型路由：请求里的 {@code model} -> 一串有序候选。
 * <p>
 * 分成三步，顺序不能换：
 * <ol>
 *   <li><b>解析模型条目</b>：{@code model} 在配置里必须是一个模型 API；
 *       没有声明的名字回 404，不静默改路——客户端写错模型名比 404 难查得多；</li>
 *   <li><b>展开变体池</b>：每个变体（provider × 上游模型名）都是一个候选；</li>
 *   <li><b>按策略排序</b>：weight / latency-first / canary / priority，
 *       再把 {@code fallback} 里声明的模型名逐个解析追加到链尾（最多 3 跳）。</li>
 * </ol>
 * 这里只做决策，不发请求：{@link #decide} 是纯函数（除了 latency-first 读取的延迟统计），
 * 因此选路逻辑可以完全脱离网络单测。
 */
public final class ModelRouter {
    private static final String DEFAULT_STRATEGY = "weight";
    private static final int MAX_FALLBACK = 3;

    private final ConfigStore store;
    private final LatencyStats latency;

    public ModelRouter(ConfigStore store, LatencyStats latency) {
        this.store = store;
        this.latency = latency;
    }

    /**
     * @param requestModel 客户端请求体里的 model（模型条目名）
     * @param headers      已转小写的请求头，canary 分桶用
     */
    public RouteDecision decide(String requestModel, Map<String, String> headers) {
        FerryConfig config = store.current();
        ModelConfig model = config.model(requestModel);
        if (model == null) {
            return new RouteDecision(requestModel, DEFAULT_STRATEGY, Collections.<Candidate>emptyList());
        }
        String strategy = model.strategy();

        List<Candidate> candidates = new ArrayList<Candidate>();
        for (VariantConfig variant : model.variants()) {
            candidates.add(new Candidate(variant.provider(), variant.upstreamModel(), variant.weight()));
        }
        order(candidates, strategy, headers);

        // 降级链是"用户显式声明的兜底"：逐个解析 fallback 模型名的变体池，
        // 追加在策略排序结果之后；同一个候选只出现一次。
        if (!model.fallback().isEmpty()) {
            Set<String> seen = new HashSet<String>();
            for (Candidate c : candidates) {
                seen.add(c.key());
            }
            int hops = 0;
            for (String fallbackModel : model.fallback()) {
                if (hops >= MAX_FALLBACK) {
                    break;
                }
                ModelConfig fallbackConfig = config.model(fallbackModel);
                if (fallbackConfig == null) {
                    continue;
                }
                for (VariantConfig variant : fallbackConfig.variants()) {
                    Candidate c = new Candidate(variant.provider(), variant.upstreamModel(), variant.weight());
                    if (seen.add(c.key()) && hops < MAX_FALLBACK) {
                        candidates.add(c);
                        hops++;
                    }
                }
            }
        }
        return new RouteDecision(requestModel, strategy, candidates);
    }

    // ------------------------------------------------------------------ 策略

    private void order(List<Candidate> candidates, String strategy, Map<String, String> headers) {
        if ("latency-first".equals(strategy)) {
            Collections.sort(candidates, new Comparator<Candidate>() {
                @Override
                public int compare(Candidate a, Candidate b) {
                    long la = latency.nanos(a.key());
                    long lb = latency.nanos(b.key());
                    // -1 表示还没数据：排在前面，让它先跑一次把数据攒出来
                    if (la < 0 && lb < 0) {
                        return Integer.compare(b.weight(), a.weight());
                    }
                    if (la < 0) {
                        return -1;
                    }
                    if (lb < 0) {
                        return 1;
                    }
                    return Long.compare(la, lb);
                }
            });
        } else if ("weight".equals(strategy)) {
            Candidate primary = pickByWeight(candidates);
            promote(candidates, primary);
        } else if ("canary".equals(strategy)) {
            Candidate primary = pickByBucket(candidates, headers);
            promote(candidates, primary);
        }
        // priority（默认分支）：保持配置顺序，变体池就是按配置顺序构建的
    }

    /**
     * 加权选出主选后放到链首，其余按权重降序排（作为降级次序）。
     */
    private static void promote(List<Candidate> candidates, Candidate primary) {
        candidates.remove(primary);
        Collections.sort(candidates, new Comparator<Candidate>() {
            @Override
            public int compare(Candidate a, Candidate b) {
                return Integer.compare(b.weight(), a.weight());
            }
        });
        candidates.add(0, primary);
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
        return sweep(candidates, hit);
    }

    /**
     * canary 分桶：同一个用户必须稳定命中同一个桶，否则灰度变成了随机抖动。
     * 分桶键优先取 {@code x-ferry-user}，其次 Authorization，最后退化到全量同桶。
     */
    private static Candidate pickByBucket(List<Candidate> candidates, Map<String, String> headers) {
        String bucketKey = headers.get("x-ferry-user");
        if (bucketKey == null) {
            bucketKey = headers.get("authorization");
        }
        if (bucketKey == null) {
            bucketKey = "";
        }
        int total = 0;
        for (Candidate c : candidates) {
            total += Math.max(0, c.weight());
        }
        if (total <= 0) {
            return candidates.get(0);
        }
        int hit = Math.floorMod(bucketKey.hashCode(), total);
        return sweep(candidates, hit);
    }

    private static Candidate sweep(List<Candidate> candidates, int hit) {
        for (Candidate c : candidates) {
            hit -= Math.max(0, c.weight());
            if (hit < 0) {
                return c;
            }
        }
        return candidates.get(0);
    }
}

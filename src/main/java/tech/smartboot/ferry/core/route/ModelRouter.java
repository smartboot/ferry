/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.route;

import tech.smartboot.ferry.core.config.ConfigStore;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.core.config.ProviderConfig;
import tech.smartboot.ferry.core.config.RouteConfig;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 模型路由：请求里的 {@code model} + 路径 + header -> 一串有序候选。
 * <p>
 * 分成三步，顺序不能换：
 * <ol>
 *   <li><b>匹配路由</b>：路径 + header 决定用哪条 {@link RouteConfig}（可能为空，空则直连）；</li>
 *   <li><b>解析别名</b>：{@code auto / fast / cheap / strong} 这类语义别名没有对应的上游模型，
 *       候选池是"全部 provider × 全部模型"；具体模型名则只取声明了它的 provider；</li>
 *   <li><b>按策略排序</b>：cost-first / latency-first / weight / canary / priority，
 *       再把 {@code fallback} 里的 provider 追加到链尾（最多 3 跳）。</li>
 * </ol>
 * 这里只做决策，不发请求：{@link #decide} 是纯函数（除了 latency-first 读取的延迟统计），
 * 因此选路逻辑可以完全脱离网络单测。
 */
public final class ModelRouter {
    /**
     * 语义别名。必须是有限集合——如果把"任何 provider 都没声明的模型名"都当别名，
     * 客户端写错模型名就会被静默路由到别的模型，比 404 难查得多。
     */
    private static final Set<String> ALIASES = new HashSet<String>(
            Arrays.asList("auto", "fast", "cheap", "strong"));

    private static final String DEFAULT_STRATEGY = "cost-first";
    private static final int MAX_FALLBACK = 3;

    private final ConfigStore store;
    private final LatencyStats latency;

    public ModelRouter(ConfigStore store, LatencyStats latency) {
        this.store = store;
        this.latency = latency;
    }

    /**
     * @param requestModel 客户端请求体里的 model
     * @param path         请求路径，用于路由匹配
     * @param headers      已转小写的请求头，用于路由匹配与 canary 分桶
     */
    public RouteDecision decide(String requestModel, String path, Map<String, String> headers) {
        FerryConfig config = store.current();
        RouteConfig route = matchRoute(config, requestModel, path, headers);
        String target = route != null ? route.model() : requestModel;
        String strategy = route != null ? route.strategy() : DEFAULT_STRATEGY;

        List<Candidate> candidates = new ArrayList<Candidate>();
        if (ALIASES.contains(target)) {
            for (ProviderConfig provider : config.providers().values()) {
                for (String model : provider.models()) {
                    candidates.add(new Candidate(provider, model));
                }
            }
        } else {
            for (ProviderConfig provider : config.providersForModel(target)) {
                candidates.add(new Candidate(provider, target));
            }
        }

        if (candidates.isEmpty()) {
            return new RouteDecision(route, requestModel, target, strategy, candidates);
        }

        order(candidates, strategy, headers);

        // 降级链是"用户显式声明的兜底"，排在策略排序结果之后；同一个候选只出现一次。
        if (route != null && !route.fallback().isEmpty()) {
            Set<String> seen = new HashSet<String>();
            for (Candidate c : candidates) {
                seen.add(c.key());
            }
            int hops = 0;
            for (String name : route.fallback()) {
                if (hops >= MAX_FALLBACK) {
                    break;
                }
                ProviderConfig provider = config.provider(name);
                if (provider == null) {
                    continue;
                }
                Candidate c = new Candidate(provider,
                        provider.supports(target) ? target : provider.models().get(0));
                if (seen.add(c.key())) {
                    candidates.add(c);
                    hops++;
                }
            }
        }
        return new RouteDecision(route, requestModel, target, strategy, candidates);
    }

    // ------------------------------------------------------------------ 匹配

    static RouteConfig matchRoute(FerryConfig config, String requestModel, String path,
                                  Map<String, String> headers) {
        for (RouteConfig route : config.routes()) {
            if (!pathMatches(route.path(), path)) {
                continue;
            }
            if (!route.matchModel().isEmpty() && !route.matchModel().equals(requestModel)) {
                continue;
            }
            if (headersMatch(route.headers(), headers)) {
                return route;
            }
        }
        return null;
    }

    static boolean pathMatches(String pattern, String path) {
        if (pattern.endsWith("*")) {
            return path.startsWith(pattern.substring(0, pattern.length() - 1));
        }
        return pattern.equals(path);
    }

    static boolean headersMatch(Map<String, String> expected, Map<String, String> actual) {
        for (Map.Entry<String, String> e : expected.entrySet()) {
            String v = actual.get(e.getKey().toLowerCase());
            if (v == null || !v.equals(e.getValue())) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ 策略

    private void order(List<Candidate> candidates, String strategy, Map<String, String> headers) {
        if ("cost-first".equals(strategy)) {
            Collections.sort(candidates, new Comparator<Candidate>() {
                @Override
                public int compare(Candidate a, Candidate b) {
                    int c = Double.compare(a.provider().priceScore(), b.provider().priceScore());
                    return c != 0 ? c : Integer.compare(b.provider().weight(), a.provider().weight());
                }
            });
        } else if ("latency-first".equals(strategy)) {
            Collections.sort(candidates, new Comparator<Candidate>() {
                @Override
                public int compare(Candidate a, Candidate b) {
                    long la = latency.nanos(a.key());
                    long lb = latency.nanos(b.key());
                    // -1 表示还没数据：排在前面，让它先跑一次把数据攒出来
                    if (la < 0 && lb < 0) {
                        return Integer.compare(b.provider().weight(), a.provider().weight());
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
            candidates.remove(primary);
            Collections.sort(candidates, new Comparator<Candidate>() {
                @Override
                public int compare(Candidate a, Candidate b) {
                    return Integer.compare(b.provider().weight(), a.provider().weight());
                }
            });
            candidates.add(0, primary);
        } else if ("canary".equals(strategy)) {
            Candidate primary = pickByBucket(candidates, headers);
            candidates.remove(primary);
            Collections.sort(candidates, new Comparator<Candidate>() {
                @Override
                public int compare(Candidate a, Candidate b) {
                    return Integer.compare(b.provider().weight(), a.provider().weight());
                }
            });
            candidates.add(0, primary);
        }
        // priority（默认分支）：保持配置顺序，pool 已经是按配置顺序构建的
    }

    private static Candidate pickByWeight(List<Candidate> candidates) {
        List<Candidate> onePerProvider = firstPerProvider(candidates);
        int total = 0;
        for (Candidate c : onePerProvider) {
            total += Math.max(0, c.provider().weight());
        }
        if (total <= 0) {
            return candidates.get(0);
        }
        int hit = ThreadLocalRandom.current().nextInt(total);
        for (Candidate c : onePerProvider) {
            hit -= Math.max(0, c.provider().weight());
            if (hit < 0) {
                return c;
            }
        }
        return candidates.get(0);
    }

    /**
     * 权重是"provider 级"的，不能按候选数放大：
     * 一个 provider 声明了 3 个模型，不该因此拿到 3 倍流量。
     */
    private static List<Candidate> firstPerProvider(List<Candidate> candidates) {
        List<Candidate> list = new ArrayList<Candidate>();
        Set<String> seen = new HashSet<String>();
        for (Candidate c : candidates) {
            if (seen.add(c.provider().name())) {
                list.add(c);
            }
        }
        return list;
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
        for (Candidate c : firstPerProvider(candidates)) {
            total += Math.max(0, c.provider().weight());
        }
        if (total <= 0) {
            return candidates.get(0);
        }
        int hit = Math.floorMod(bucketKey.hashCode(), total);
        for (Candidate c : firstPerProvider(candidates)) {
            hit -= Math.max(0, c.provider().weight());
            if (hit < 0) {
                return c;
            }
        }
        return candidates.get(0);
    }
}

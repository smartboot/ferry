/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.controller.dataplane;

import tech.smartboot.ferry.config.FallbackConfig;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.config.ModelConfig;
import tech.smartboot.ferry.config.RouteStrategy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 把公开模型名解析为不可变的有序候选计划：按权重选主候选、其余按权重降序排列，
 * 再追加去重后的显式 fallback。纯配置决策，不触碰网络与运行时 Provider 资源
 * （{@code ModelApiConfig} 与 {@code RouteStrategy} 均为不可变快照值对象）。
 * <p>
 * 与两个"路由"概念区分：feat 的 {@code Router} 是 HTTP 路径表，{@link RouterTable}
 * 负责持有与换代那张表；本类做的是模型 → 候选链的规划（方法名就叫 {@link #plan}）。
 * 归属 dataplane：唯一消费方 {@link ModelApiHandler} 就在身边（同包免 import）。
 */
public final class RoutePlanner {
    private final ModelApiConfig api;

    public RoutePlanner(ModelApiConfig api) {
        if (api == null) {
            throw new IllegalArgumentException("model api config must not be null");
        }
        this.api = api;
    }

    public List<RouteStrategy> plan(String requestModel) {
        ModelConfig model = api.model(requestModel);
        if (model == null) {
            return Collections.emptyList();
        }

        List<RouteStrategy> strategies = new ArrayList<RouteStrategy>(model.variants());

        // Choose one weighted primary; order remaining variants by descending weight.
        RouteStrategy primary = pickByWeight(strategies);
        strategies.remove(primary);
        strategies.sort((a, b) -> Integer.compare(b.weight(), a.weight()));
        strategies.add(0, primary);

        // Explicit fallbacks follow model variants in configuration order.
        Set<String> seen = new HashSet<String>();
        for (RouteStrategy strategy : strategies) {
            seen.add(key(strategy.provider(), normalizeModel(strategy.upstreamModel(), requestModel)));
        }
        for (FallbackConfig fallback : api.fallback()) {
            String upstreamModel = normalizeModel(fallback.model(), requestModel);
            if (seen.add(key(fallback.provider(), upstreamModel))) {
                strategies.add(new RouteStrategy(fallback.provider(), upstreamModel, 0));
            }
        }

        List<RouteStrategy> candidates = new ArrayList<RouteStrategy>(strategies.size());
        for (RouteStrategy strategy : strategies) {
            candidates.add(new RouteStrategy(strategy.provider(),
                    normalizeModel(strategy.upstreamModel(), requestModel), strategy.weight()));
        }
        return Collections.unmodifiableList(candidates);
    }

    private static String normalizeModel(String configuredModel, String requestModel) {
        return configuredModel == null || configuredModel.trim().isEmpty() ? requestModel : configuredModel;
    }

    private static String key(String provider, String model) {
        return provider.length() + ":" + provider + model;
    }

    private static RouteStrategy pickByWeight(List<RouteStrategy> strategies) {
        long total = 0;
        for (RouteStrategy strategy : strategies) {
            total += Math.max(0, strategy.weight());
        }
        if (total <= 0) {
            return strategies.get(0);
        }
        long hit = ThreadLocalRandom.current().nextLong(total);
        for (RouteStrategy strategy : strategies) {
            hit -= Math.max(0, strategy.weight());
            if (hit < 0) {
                return strategy;
            }
        }
        return strategies.get(0);
    }
}

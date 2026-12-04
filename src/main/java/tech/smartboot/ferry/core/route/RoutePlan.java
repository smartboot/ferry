/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.core.route;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable ordered destinations for one gateway request.
 */
public final class RoutePlan {
    private static final RoutePlan EMPTY = new RoutePlan(Collections.<RouteCandidate>emptyList());

    private final List<RouteCandidate> candidates;

    public RoutePlan(List<RouteCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            this.candidates = Collections.emptyList();
        } else {
            this.candidates = Collections.unmodifiableList(new ArrayList<RouteCandidate>(candidates));
        }
    }

    public static RoutePlan empty() {
        return EMPTY;
    }

    public List<RouteCandidate> candidates() {
        return candidates;
    }

    public boolean isEmpty() {
        return candidates.isEmpty();
    }
}

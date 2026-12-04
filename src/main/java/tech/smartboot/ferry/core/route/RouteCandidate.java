/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.core.route;

/**
 * One concrete runtime destination selected for a request.
 * Unlike RouteStrategy, this contains no configuration weight.
 */
public final class RouteCandidate {
    private final String provider;
    private final String upstreamModel;

    public RouteCandidate(String provider, String upstreamModel) {
        if (provider == null || provider.trim().isEmpty()) {
            throw new IllegalArgumentException("provider must not be blank");
        }
        if (upstreamModel == null || upstreamModel.trim().isEmpty()) {
            throw new IllegalArgumentException("upstreamModel must not be blank");
        }
        this.provider = provider;
        this.upstreamModel = upstreamModel;
    }

    public String provider() {
        return provider;
    }

    public String upstreamModel() {
        return upstreamModel;
    }

    @Override
    public String toString() {
        return provider + "/" + upstreamModel;
    }
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一份完整配置快照。
 * <p>
 * 铁律（见 docs/adr/0001-config-snapshot.md）：路由层与转发层只读这个对象，
 * 永远不知道它是从文件、etcd 还是控制面来的。快照构建完即不可变，热加载是"整份替换"。
 */
public final class FerryConfig {
    private final int port;
    private final String host;
    private final int maxBodySize;
    private final Map<String, ProviderConfig> providers;
    private final List<RouteConfig> routes;

    public FerryConfig(int port, String host, int maxBodySize,
                       Map<String, ProviderConfig> providers, List<RouteConfig> routes) {
        this.port = port;
        this.host = host;
        this.maxBodySize = maxBodySize;
        this.providers = Collections.unmodifiableMap(new LinkedHashMap<String, ProviderConfig>(providers));
        this.routes = Collections.unmodifiableList(new ArrayList<RouteConfig>(routes));
    }

    public int port() {
        return port;
    }

    public String host() {
        return host;
    }

    public int maxBodySize() {
        return maxBodySize;
    }

    /**
     * 按配置文件顺序返回，这个顺序就是 priority 策略的排序依据。
     */
    public Map<String, ProviderConfig> providers() {
        return providers;
    }

    public List<RouteConfig> routes() {
        return routes;
    }

    public ProviderConfig provider(String name) {
        return providers.get(name);
    }

    /**
     * 声明了该模型的 provider 列表，按配置顺序返回；未知模型返回空列表。
     */
    public List<ProviderConfig> providersForModel(String model) {
        List<ProviderConfig> list = new ArrayList<ProviderConfig>(2);
        for (ProviderConfig provider : providers.values()) {
            if (provider.supports(model)) {
                list.add(provider);
            }
        }
        return list;
    }

    /**
     * {@code /v1/models} 的返回内容：业务侧能看到的"模型名"，
     * 既包括上游真实模型，也包括路由里声明的别名（auto / fast ...）。
     */
    public Set<String> exposedModels() {
        Set<String> models = new LinkedHashSet<String>();
        for (ProviderConfig provider : providers.values()) {
            models.addAll(provider.models());
        }
        for (RouteConfig route : routes) {
            models.add(route.model());
        }
        return models;
    }

    public String modelsJson() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"object\":\"list\",\"data\":[");
        boolean first = true;
        for (String model : exposedModels()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"id\":\"").append(model)
                    .append("\",\"object\":\"model\",\"owned_by\":\"ferry\"}");
        }
        sb.append("]}");
        return sb.toString();
    }
}

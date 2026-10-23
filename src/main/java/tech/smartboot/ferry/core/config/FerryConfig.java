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
 * <p>
 * 结构对标阿里云 AI 网关：{@code providers} 只管连接，{@code models} 是客户端可见的
 * 模型 API，每个模型名可关联多个 provider 变体。
 */
public final class FerryConfig {
    private final Map<String, ProviderConfig> providers;
    private final Map<String, ModelConfig> models;

    public FerryConfig(Map<String, ProviderConfig> providers, List<ModelConfig> modelList) {
        this.providers = Collections.unmodifiableMap(new LinkedHashMap<String, ProviderConfig>(providers));
        Map<String, ModelConfig> byName = new LinkedHashMap<String, ModelConfig>();
        for (ModelConfig model : modelList) {
            byName.put(model.name(), model);
        }
        this.models = Collections.unmodifiableMap(byName);
    }

    /**
     * 按配置文件顺序返回，这个顺序就是 priority 策略的排序依据。
     */
    public Map<String, ProviderConfig> providers() {
        return providers;
    }

    public ProviderConfig provider(String name) {
        return providers.get(name);
    }

    /**
     * 模型名 -> 模型条目。客户端请求里的 {@code model} 就在这里查。
     */
    public ModelConfig model(String name) {
        return models.get(name);
    }

    public Map<String, ModelConfig> models() {
        return models;
    }

    /**
     * {@code /v1/models} 的返回内容：业务侧能看到的模型名，就是配置里声明的全部模型条目。
     */
    public Set<String> exposedModels() {
        return new LinkedHashSet<String>(models.keySet());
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

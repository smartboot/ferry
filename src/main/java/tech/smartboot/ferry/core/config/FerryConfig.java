/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一份完整配置快照。
 * <p>
 * 铁律（见 docs/adr/0001-config-snapshot.md）：路由层与转发层只读这个对象，
 * 永远不知道它是从文件、etcd 还是控制面来的。快照构建完即不可变，热加载是"整份替换"。
 * <p>
 * 结构对标阿里云 AI 网关：{@code services} 只管连接，{@code model-apis} 是客户端
 * 可见的调用入口（路由 URL + 模型路由），每个模型名可关联多个服务变体。
 */
public final class FerryConfig {
    private final Map<String, ServiceConfig> services;
    private final List<ModelApiConfig> modelApis;

    public FerryConfig(Map<String, ServiceConfig> services, List<ModelApiConfig> modelApis) {
        this.services = Collections.unmodifiableMap(new LinkedHashMap<String, ServiceConfig>(services));
        this.modelApis = Collections.unmodifiableList(new ArrayList<ModelApiConfig>(modelApis));
    }

    /**
     * 按配置文件顺序返回。名称 -> 服务。
     */
    public Map<String, ServiceConfig> services() {
        return services;
    }

    public ServiceConfig service(String name) {
        return services.get(name);
    }

    public List<ModelApiConfig> modelApis() {
        return modelApis;
    }

    /**
     * 请求 URI 命中的模型 API：**最长 base-path 优先**。
     * {@code /} 与 {@code /internal} 并存时，{@code /internal/v1/chat/completions}
     * 必须归 {@code /internal}，否则"内网入口"会被根入口吞掉。
     * 没有任何入口匹配返回 null。
     */
    public ModelApiConfig matchApi(String uri) {
        ModelApiConfig best = null;
        for (ModelApiConfig api : modelApis) {
            if (!api.matches(uri)) {
                continue;
            }
            if (best == null || api.basePath().length() > best.basePath().length()) {
                best = api;
            }
        }
        return best;
    }
}

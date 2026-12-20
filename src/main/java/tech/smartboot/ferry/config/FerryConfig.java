/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.config;

import tech.smartboot.feat.cloud.annotation.Bean;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一份完整配置快照，同时是容器里的装配 Bean（{@code @Bean("config")}）。
 * <p>
 * 铁律：路由层与转发层只读这个对象，
 * 永远不知道它是从文件、etcd 还是控制面来的。快照构建完即不可变，热加载是"整份替换"。
 * <p>
 * 结构对标阿里云 AI 网关：{@code services} 只管连接，{@code model-apis} 是客户端
 * 可见的调用入口（路由 URL + 模型路由），每个模型名可关联多个服务变体。
 * <p>
 * <b>纯快照、纯内存、可裸测</b>：本类不依赖持久层，装载编排（DB 种子导入 /
 * 首次装填 / 单价快照注入）在 {@code controller.dataplane.ConfigCenter}
 * （order=1）里完成。<b>实例化只有一条路</b>：无参构造（feat-cloud-aot 生成代码与
 * {@link ConfigLoader} 共用），数据装填有三种——{@link ConfigLoader} 解析完调
 * {@link #populate(Map, List)}（包内可见）、{@link #load(Map, List, AdminConfig)}
 * （跨包装填入口，ConfigCenter 调用）、运行期热更新则是整份新快照替换。
 * <p>
 * <b>顺序契约</b>：容器的 {@code @Autowired} 在 postConstruct 之前执行；装载发生在
 * {@code ConfigCenter}（order=1）的 {@code @PostConstruct}，一切会读配置的 Bean
 * （ProviderRegistry order=100 都晚于它；数据面读取方 DataPlaneController 是
 * Controller 单元 order=127，装配晚于全部 Bean）
 * ——order 乱了不会静默读空，getter 的未装载守卫会直接抛异常让启动失败。
 */
@Bean(value = "config", order = 0)
public final class FerryConfig {
    private Map<String, UpstreamConfig> services;
    private List<ModelApiConfig> modelApis;
    private AdminConfig admin;

    /**
     * 无参构造。feat-cloud-aot 生成代码与 {@link ConfigLoader} 共用；
     * 构造完的对象必须经 {@link #load(Map, List, AdminConfig)} 或
     * {@link #populate(Map, List)} 装填后才有数据（getter 有未装载守卫）。
     */
    public FerryConfig() {
    }

    /**
     * {@link ConfigLoader} 的装填入口（包内可见）。装填即封口：unmodifiable 包装后不可再变。
     */
    void populate(Map<String, UpstreamConfig> loadedServices, List<ModelApiConfig> loadedModelApis) {
        this.services = Collections.unmodifiableMap(new LinkedHashMap<String, UpstreamConfig>(loadedServices));
        this.modelApis = Collections.unmodifiableList(new ArrayList<ModelApiConfig>(loadedModelApis));
    }

    /**
     * 带 admin 段的装填入口（包内可见）。
     */
    void populate(Map<String, UpstreamConfig> loadedServices, List<ModelApiConfig> loadedModelApis,
                  AdminConfig loadedAdmin) {
        populate(loadedServices, loadedModelApis);
        this.admin = loadedAdmin;
    }

    /**
     * 跨包装填入口（{@code ConfigCenter} 启动装配时调用）。
     * 与 {@link #populate(Map, List, AdminConfig)} 等价但 public。
     */
    public void load(Map<String, UpstreamConfig> loadedServices, List<ModelApiConfig> loadedModelApis,
                     AdminConfig loadedAdmin) {
        this.services = Collections.unmodifiableMap(new LinkedHashMap<String, UpstreamConfig>(loadedServices));
        this.modelApis = Collections.unmodifiableList(new ArrayList<ModelApiConfig>(loadedModelApis));
        this.admin = loadedAdmin;
    }

    /**
     * 按配置文件顺序返回。名称 -> 服务。
     */
    public Map<String, UpstreamConfig> services() {
        if (services == null) {
            throw new IllegalStateException("配置尚未装载（装载由 ConfigCenter 在 order=1 完成）");
        }
        return services;
    }

    public UpstreamConfig service(String name) {
        return services().get(name);
    }

    public List<ModelApiConfig> modelApis() {
        if (modelApis == null) {
            throw new IllegalStateException("配置尚未装载（装载由 ConfigCenter 在 order=1 完成）");
        }
        return modelApis;
    }

    /**
     * 管理面配置。未配置 admin 段时返回关闭状态的实例（管理端点整体不可用）。
     */
    public AdminConfig admin() {
        if (admin == null) {
            throw new IllegalStateException("配置尚未装载（装载由 ConfigCenter 在 order=1 完成）");
        }
        return admin;
    }
}

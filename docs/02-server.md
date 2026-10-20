# 02 · 服务端：基于 Feat Cloud

> [Ferry 文档](README.md) › 服务端
>
> 上一篇：[01 总体架构](01-architecture.md) ｜ 下一篇：[03 Provider 对接](03-provider.md)

Ferry 的进程、路由、Bean 全部交给 [Feat Cloud](https://gitee.com/smartboot/feat)。这一篇只讲"怎么用"，不讲框架原理。

## 2.1 装配

```java
public final class FerryServer {
    public static HttpServer start(FerryConfig config) throws Exception {
        ConfigStore store = new ConfigStore(config);
        ChatProxy proxy = new ChatProxy(store);

        return FeatCloud.cloudServer(opt -> {
            opt.setPackages("tech.smartboot.ferry");      // 扫描 @Controller
            opt.registerBean("configStore", store);        // 按参数名注入
            opt.registerBean("chatProxy", proxy);
            opt.registerBean("router", opt.getRouter());   // 供 @Bean 注册数据面路由
        }).start();
    }
}
```

三条硬规则：

1. `@Bean` 方法参数**按参数名**从容器取，外部注册的 Bean key 必须和参数名一致；
2. `@Autowired` 按**字段名**注入；
3. `FeatCloud.cloudServer()` 内部已经调用过 `server.httpHandler(router)`，**不能再包一层 handler**，否则抛 `IllegalStateException`。

## 2.2 两类路由

| 类型 | 写法 | 适用 | 原因 |
|---|---|---|---|
| 注解路由 | `@Controller` + `@RequestMapping` | `/v1/models`、`/admin/*`、`/metrics`、`/healthz` | 纯请求-响应，不需要感知连接关闭 |
| 手工路由 | `router.route(path, method, handler)` | `/v1/chat/completions`、`/v1/embeddings` | 需要 `onClose` 取消上游 |

**判断标准只有一条：这个接口需不需要知道连接什么时候断。**

```java
@Controller
public class FerryController {

    @RequestMapping(value = "/v1/models", method = RequestMethod.GET)
    public String models() {
        return configStore.modelsJson();
    }

    @Bean
    public ChatRoute chatRoute(Router router, ConfigStore store, ChatProxy proxy) {
        ChatRoute route = new ChatRoute(store, proxy);
        router.route("/v1/chat/completions", "POST", route);
        router.route("/v1/embeddings", "POST", route);
        return route;
    }
}
```

为什么转发端点不能用注解？`Router.onHeaderComplete` 命中路由后会把 `serverHandler` 换成注解生成的匿名 `RouterHandler`，它只实现 `handle()`，`onClose` 走接口默认空实现——于是"客户端断开就取消上游"的能力直接消失。完整分析见 [ADR-0002](adr/0002-data-plane-router.md)。

## 2.3 异步响应生命周期

Feat 的 `HttpHandler` 在方法返回后会检查 `CompletableFuture`：**已完成就认为响应结束**，`keepConnection` 不成立就关连接。

因此：

| 路径 | 动作 |
|---|---|
| 正常结束 | `future.complete(null)` |
| 上游失败且未提交响应头 | 写错误响应，再 `complete` |
| 上游失败且已提交响应头 | 直接断开，不 `complete` |
| 客户端断开 | **不 `complete`** |

最后一条反直觉，但必须这样：连接已经死了，`complete` 只会让框架再走一遍 `keepConnection → finishResponse → FeatOutputStream#close()`，对已关闭的 writeBuffer 写入必然失败，刷一屏 `SEVERE IOException`。用户关页面是正常事件，不该产生这个日志。

## 2.4 请求体读取

数据面统一用 `AsyncBodyReadUpgrade`：body 先异步攒进 `ByteBuffer`，攒满后 `setInputStream`，再从内存读——**不占网络线程**。

```java
request.setUpgrade(new AsyncBodyReadUpgrade(...));
```

已知限制：只对带 `Content-Length` 的请求生效；chunked 请求体仍走同步读。OpenAI SDK 默认带长度，影响可控，记录在 [09 风险](09-roadmap.md)。

## 2.5 横切：Interceptor

管理面与轻量横切（鉴权、CORS、访问日志）用 Feat Cloud 的 `InterceptorFunction` / `InterceptorChain`：

```java
public interface InterceptorFunction {
    Object apply(InterceptorChain chain) throws Throwable;
}
```

数据面的治理链**不用**这个，走 Ferry 自己的 `Filter`——因为它要参与流式生命周期，还要能被插件扩展，见 [06 插件与配额](06-plugins-quota.md)。

## 2.6 编译期约束

- `@RequestMapping` 是**编译期注解**（`RetentionPolicy.SOURCE`），路由由 `feat-cloud-aot` 的注解处理器生成；新增控制器必须重新编译，不能靠运行时扫描。
- `feat.yaml` 必须在编译期就能读到，放在 `src/main/resources`。
- 注解处理器还会重写 `META-INF/services/tech.smartboot.feat.cloud.CloudService`，别手工维护这个文件。

## 2.7 线程模型

feat-core 的 `HttpClient` 默认会为每个客户端自建 `AsynchronousChannelGroup`——**等于每条上游连接一组线程**，1000 并发直接 `unable to create new native thread`。

Ferry 的做法：所有 provider 共享一个 group，线程数 = `max(4, cores * 2)`，在 `UpstreamPool` 初始化时创建并注入 `HttpOptions`。

---

**相关文档**：[01 总体架构](01-architecture.md) ｜ [04 流式代理](04-streaming.md) ｜ [ADR-0002](adr/0002-data-plane-router.md)

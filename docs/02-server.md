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
            opt.registerBean("router", opt.getRouter());   // 兜底注册用，Feat 支持 /* 后移除
        }).start();
    }
}
```

三条硬规则：

1. `@Bean` 方法参数**按参数名**从容器取，外部注册的 Bean key 必须和参数名一致；
2. `@Autowired` 按**字段名**注入；
3. `FeatCloud.cloudServer()` 内部已经调用过 `server.httpHandler(router)`，**不能再包一层 handler**，否则抛 `IllegalStateException`。

## 2.2 数据面入口：`/*` 返回 RouterHandler

服务端只保留一种数据面写法：Controller 里一条通配路由，**方法返回 `RouterHandler`**。
框架把这个实例设为 `serverHandler`，由它在 `handle()` 里根据请求体的 `model` 动态决定走哪个上游。

```java
@Controller
public class GatewayController {

    /** 元数据端点：纯请求-响应，注解直接返回即可 */
    @RequestMapping(value = "/v1/models", method = RequestMethod.GET)
    public String models() {
        return configStore.modelsJson();
    }

    /** 数据面入口：返回 RouterHandler，连接后续交给它 */
    @RequestMapping("/*")
    public RouterHandler dataPlane() {
        return new ChatRoute(configStore, chatProxy);
    }
}
```

为什么必须返回 `RouterHandler`：`Router.onHeaderComplete` 命中路由后会把 `serverHandler` 换成
**控制器方法的返回值**。返回 `RouterHandler`，`onClose` 就能回到我们自己的实现；
返回 `void` / `String`，框架生成只实现 `handle()` 的匿名处理器，`onClose` 走默认空实现，
"客户端断开 → 取消上游"直接失效。完整分析见 [ADR-0002](adr/0002-data-plane-router.md)。

### 当前限制与兜底

Feat Cloud 目前**不支持**控制器方法返回 `RouterHandler`（后续版本支持）。在那之前，M1 用兜底写法：
在 `@Bean` 方法里拿 `Router` 显式注册已知的数据面路径。

```java
// M1 兜底：Feat 支持返回 RouterHandler 后删除
@Bean
public ChatRoute dataPlaneFallback(Router router, ConfigStore store, ChatProxy proxy) {
    ChatRoute route = new ChatRoute(store, proxy);
    router.route("/v1/chat/completions", "POST", route);
    router.route("/v1/completions", "POST", route);
    router.route("/v1/embeddings", "POST", route);
    return route;
}
```

| | `/*` 返回 RouterHandler（目标） | 显式 `router.route`（M1 兜底） |
|---|---|---|
| 新增端点 | 不用改代码 | 每个路径注册一次 |
| 404 处理 | 由 `ChatRoute` 兜底 | 未注册路径由框架返回 |
| 依赖 | 需 Feat 支持 | 当前版本可用 |

### 三条待验证

1. **通配符支持**：`feat-cloud-aot` 是编译期生成路由，是否支持 `/*` 这种通配路径需要确认；
   若不支持，目标形态要退一步（例如固定前缀 `/v1/*`，或等 Feat 补齐）。
2. **匹配优先级**：`/*` 不能吞掉 `/v1/models`、`/admin/*`、`/metrics`。需确认 Feat 的匹配顺序；
   若不保证"精确优先"，就把 `/*` 的注册排在最后，或在 `ChatRoute` 里显式排除这些前缀。
3. **实例生命周期**：`ChatRoute` 必须无状态，建议在 Controller 里持有一个单例、方法直接返回它
   （避免每请求 `new`）；模型路由的决策放在 `handle()` 内按请求体计算，不要做成"构造时绑定某个上游"。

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

## 2.7 两端异步：直接用 Feat 的 server / client 能力

Feat 的异步能力在两端都有，Ferry 不需要另造一套，只要**把两端的 Future 串起来**。

### 服务端（收请求）

| 场景 | Feat API | 说明 |
|---|---|---|
| 普通请求 | `RouterHandler#handle(Context, CompletableFuture<Void>)` | 方法立即返回，处理完成再 `complete` |
| Feat Cloud 控制器 | `AsyncResponse` | 包装 `CompletableFuture`，完成后自动写回 |
| 流式响应 | `request.upgrade(new SSEUpgrade(){...})` → `SseEmitter#send` | 切到 SSE 模式，逐条发事件 |
| 请求体 | `AsyncBodyReadUpgrade` | body 异步攒入缓冲，不占 I/O 线程 |

### 客户端（转上游）

| 场景 | Feat API | 说明 |
|---|---|---|
| 非流式 | `HttpRest#submit()` → `CompletableFuture<HttpResponse>` | 拿完整响应 |
| 流式（字节） | `HttpRest#onResponseBody(Stream)` | `stream(resp, bytes, end)` 逐帧回调 |
| 流式（事件） | `HttpRest#onSSE(pred, consumer)` → `SseClient#onData` | 按 SSE 事件回调，不用自己解帧 |
| 失败 | `onFailure`，或 `onResponseHeader` 里判非 2xx | 走统一的 OpenAI 错误体 |

### 把两端接起来

非流式，一个 `thenAccept` 就接上了：

```java
httpRest.submit()
    .thenAccept(resp -> writeTo(request.getResponse(), resp))
    .whenComplete((v, err) -> {
        if (err != null) { writeError(request.getResponse(), err); }
        future.complete(null);          // 服务端的 CompletableFuture 在这里收尾
    });
```

流式，服务端先 upgrade 成 SSE，再把上游事件逐条 `send`：

```java
request.upgrade(new SSEUpgrade() {
    @Override
    public void onOpen(SseEmitter emitter) {
        httpRest.onSSE(resp -> true, sse ->
            sse.onData(event -> emitter.send(event.getData())));
    }
});
```

**整条链路只有一个 Future 链**：没有自建线程池、没有 Reactor、没有额外队列。
这就是"用 Feat 的异步"和"自己造一套异步框架"的区别。

### 三条边界

1. **不要在 Future 链上 `.get()`**：AIO 事件线程被阻塞，卡住的是这条线程上所有连接，不是一个请求；
2. **不要用 `submit()` 处理流式**：它要等整包，首字延迟直接爆炸，流式只能走 `onSSE` / `onResponseBody`；
3. **每个 Future 都要 `whenComplete` / `exceptionally` 兜底**：异步链上抛出的异常不会自己冒出来，漏了就是请求永远挂起。

需要阻塞的插件（数据库配额、第三方审核 SDK）走 `FerryExecutors.blocking()` 专用池，再把结果接回 Future 链；
这类耗时计入 `ferry_blocking_offload_seconds`，持续偏高说明有人在偷偷阻塞。

### 上游 I/O 线程组

feat-core 的 `HttpClient` 默认会为每个客户端自建 `AsynchronousChannelGroup`——**等于每条上游连接一组线程**，
1000 并发直接 `unable to create new native thread`。

Ferry 的做法：所有 provider 共享一个 group，线程数 = `max(4, cores * 2)`，
在 `UpstreamPool` 初始化时创建并注入 `HttpOptions`。

### 怎么验证

| 手段 | 判据 |
|---|---|
| 线程数监控 | 1000 并发流式下，事件线程数不随连接数增长 |
| JFR / 线程栈采样 | 事件线程上不出现 `WAITING` 于 socket read / DB 调用 |
| `ferry_blocking_offload_seconds` | 持续偏高 = 有插件在偷偷阻塞 |
| 在途计数 | `future` 未完成数 ≈ 在途请求数，压测结束归零 |

---

**相关文档**：[01 总体架构](01-architecture.md) ｜ [04 流式代理](04-streaming.md) ｜ [ADR-0002](adr/0002-data-plane-router.md)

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
        return new ChatRoute(chatProxy);   // 无参工厂 + 单例，实例里只放不可变依赖
    }
}
```

为什么必须返回 `RouterHandler`：`Router.onHeaderComplete` 命中路由后会把 `serverHandler` 换成
**控制器方法的返回值**。返回 `RouterHandler`，`onClose` 就能回到我们自己的实现；
返回 `void` / `String`，框架生成只实现 `handle()` 的匿名处理器，`onClose` 走默认空实现，
"客户端断开 → 取消上游"直接失效。完整分析见 [ADR-0002](adr/0002-data-plane-router.md)。

### Feat 侧怎么支持的（2.4.3+）

`feat-cloud-aot` 在编译期识别返回类型，返回 `RouterHandler` 的方法会被生成为：

```java
// ControllerSerializer 生成的路由注册代码（示例方法未限定 method）
router.route("/*", bean.dataPlane());
```

工厂方法的**返回值直接被注册成路由处理器**，不再套一层匿名类。所以 `serverHandler` 就是
`ChatRoute` 这个实例，`onHeaderComplete` / `handle` / `onClose` 全派发到它。

由此产生两条硬约束：

1. **工厂方法不能有参数**——注册阶段只执行一次 `bean.dataPlane()`，此时没有 `Context` 可传；带参直接编译失败；
2. **返回的必须是单例**——一次实例化、所有连接共享。`ChatRoute` 只持有 `ConfigStore` / `ChatProxy`
   这类不可变依赖，模型、租户、流式开关一律在 `handle()` 里按请求算。

### 原"三条待验证"的结论

| 待验证项 | 结论 |
|---|---|
| `feat-cloud-aot` 是否支持 `/*` 通配 | 支持。`NodePath` 的通配叶子（`TYPE_PATTERN_LEAF`）由 `patternPaths` 承接 |
| `/*` 会不会吞掉 `/v1/models`、`/admin/*` | 不会。`NodePath.match` 先查 `exactPaths`，未命中才遍历 `patternPaths` |
| 实例生命周期 | 由"建议单例"升级为"必须单例"，见上 |

兜底写法（`@Bean` 里拿 `Router` 逐条 `router.route`）**已删除**，只在
[ADR-0002](adr/0002-data-plane-router.md) 里留一段历史记录。仍需保留一条集成测试：
新增精确端点后回归 `/v1/models`、`/admin/*`、`/metrics` 未被 `/*` 接管。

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

### 客户端（调上游）

上游调用统一走 feat-ai 的 `FeatAI.chatModel(...)`，Ferry 不拼 URL、不拼 body、不解析 SSE（见 [03 §3.8](03-provider.md)）。

| 场景 | Feat API | 说明 |
|---|---|---|
| 调用 | `ChatModel#chat(messages, tools)` | 非流式，返回聚合后的 `ChatResponse` |
| 流式 | `ChatModel#chatStream(messages, tools, listener)` | 文本增量回调，网关逐条包成 OpenAI chunk |
| 连接参数 | `ChatOptions#baseUrl/apiKey/model/httpOptions` | base-url / api-key / model / 超时都由它负责 |
| 其他参数 | `ChatOptions#extraBody` | `messages` 之外的字段原样写回请求体 |
| 失败 | `CompletableFuture` 异常完成 / `ChatStreamListener#onError` | 未提交响应头时可换下一个上游，走统一错误体 |

### 把两端接起来

非流式，一个 `whenComplete` 就接上了：

```java
model.chat(messages, null).whenComplete((response, err) -> {
    if (err != null) { fallbackOrFail(request, err); return; }
    Responder.json(request, 200, completionJson(response));
    future.complete(null);
});
```

流式，`onStreamResponse` 里直接写回，`onCompletion` 收尾：

```java
model.chatStream(messages, null, new ChatStreamListener() {
    @Override
    public void onStreamResponse(String content) {
        writeChunk(request, "content", content);   // 立刻 write + flush
    }

    @Override
    public void onCompletion(ChatResponse response) {
        writeFinish(request, response);            // finish 帧 + [DONE]
        future.complete(null);
    }

    @Override
    public void onError(Throwable t) {
        fallbackOrFail(request, t);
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

# 02 · 服务端：基于 Feat Cloud

> [Ferry 文档](README.md) › 服务端
>
> 上一篇：[01 总体架构](01-architecture.md) ｜ 下一篇：[03 Provider 对接](03-provider.md)

Ferry 的进程、路由、Bean 全部交给 [Feat Cloud](https://gitee.com/smartboot/feat)。这一篇只讲"怎么用"，不讲框架原理。

## 2.1 装配

`Ferry.start(config)` 是唯一的装配入口，测试也走它——测的就是线上跑的东西。

```java
ConfigStore store = new ConfigStore(config);   // 运行时配置快照

HttpServer server = FeatCloud.cloudServer(opt -> {
    opt.setPackages("tech.smartboot.ferry");   // 扫描 @Controller / @Bean
    opt.registerBean("configStore", store);    // 运行时数据只能外部注入
});

server.listen();                                // 监听地址来自 feat.yaml 的 server 段
```

数据面对象链（`ModelRouter` → `ChatProxy` → `ChatRoute`）在 `ChatRoute` 自己身上组装：
**类级 `@Bean` 声明 Bean，`@Autowired` 注入运行时配置，`@PostConstruct` 组装对象链**
（见 §2.2）。监听参数在 feat.yaml 的 `server` 段配置（`port` / `host`），
编译期由 feat-cloud-aot 烘进 `FeatApplication`；测试用 `Ferry.start(config, port)` 注入端口，
避开 feat.yaml 的常驻端口。

两条硬规则：

1. `@Autowired` 按**字段名**注入，`registerBean` 的 key 必须和字段名一致；
2. `FeatCloud.cloudServer()` 内部已经调过 `server.httpHandler(router)`，**不能再包一层 handler**。

关停钩子只做追加，不覆盖 FeatCloud 自己注册的 `application.destroy()`——覆盖了就不会释放容器。

## 2.2 数据面入口：`@Bean` 类 + `/*` 返回 RouterHandler

```java
@Bean
public final class ChatRoute implements RouterHandler {

    @Autowired
    private ConfigStore configStore;           // 外部 Bean：运行时配置快照

    private ChatProxy proxy;

    @PostConstruct
    void init() {                              // 字段注入完成后组装对象链
        this.proxy = new ChatProxy(configStore, new ModelRouter());
    }

    // onHeaderComplete / handle / onClose ...
}

@Controller
public class GatewayController {

    @Autowired
    private ChatRoute chatRoute;

    @RequestMapping("/*")
    public RouterHandler dataPlane() {
        return chatRoute;
    }
}
```

容器的阶段顺序（feat-cloud-aot 编译期生成）：实例化 Bean → `autowired` 字段注入 →
`postConstruct` 初始化 → `router` 注册路由。所以 `dataPlane()` 被调用时 `chatRoute`
一定完成了 `@PostConstruct`——这也是把对象链组装放进 `init()` 而不是构造器的原因：
构造器执行时 `@Autowired` 字段还没注入。

`feat-cloud-aot` 在编译期把 `dataPlane()` 的返回值直接注册成路由处理器
（`router.route("/*", bean.dataPlane())`），`ChatRoute` 因此成为 `serverHandler`，
`onHeaderComplete` / `handle` / `onClose` 全派发到它。返回 `void` / `String` 时框架生成
只实现 `handle()` 的匿名处理器，`onClose` 走默认空实现，"客户端断开 → 停止写回"直接失效。
完整分析见 [ADR-0002](adr/0002-data-plane-router.md)。

由此产生两条硬约束：

1. **工厂方法不能有参数**——注册阶段只执行一次，此时没有 `Context` 可传，带参编译失败；
2. **返回的必须是单例**——一次实例化、所有连接共享。模型、租户、流式开关一律在
   `handle()` 里按请求算。

`/*` 兜住所有路径，`ChatProxy` 按 base-path 命中模型 API 后自己分发端点
（chat / models / 501 / 404）——模型列表是**按入口**变化的，精确路由表达不了。

## 2.3 异步响应生命周期

Feat 的 `HttpHandler` 在方法返回后会检查 `CompletableFuture`：**已完成就认为响应结束**，`keepConnection` 不成立就关连接。

| 路径 | 动作 |
|---|---|
| 正常结束 | `future.complete(null)` |
| 上游失败且未提交响应头 | 写错误响应，再 `complete` |
| 上游失败且已提交响应头 | 发错误事件 + `[DONE]`，再 `complete` |
| 客户端断开 | **不 `complete`** |

最后一条反直觉，但必须这样：连接已经死了，`complete` 只会让框架再走一遍
`keepConnection → finishResponse → FeatOutputStream#close()`，对已关闭的 writeBuffer 写入必然失败，
刷一屏 `SEVERE IOException`。用户关页面是正常事件，不该产生这个日志。

## 2.4 请求体读取

数据面统一用 `AsyncBodyReadUpgrade`：body 先异步攒进 `ByteBuffer`，攒满后 `setInputStream`，
再从内存读——**不占网络线程**。

```java
request.setUpgrade(new AsyncBodyReadUpgrade(request, (int) contentLength));
```

已知限制：只对带 `Content-Length`、且不超过 16MB 的请求生效；chunked 请求体仍走同步读。
OpenAI SDK 默认带长度，影响可控（[09 风险](09-roadmap.md)）。

## 2.5 编译期约束

- `@RequestMapping` 是**编译期注解**（`RetentionPolicy.SOURCE`），路由由 `feat-cloud-aot` 生成；新增控制器必须重新编译，不能靠运行时扫描。
- `feat-cloud-aot` 的 jar 里没有 `META-INF/services` 注册文件，`pom.xml` 必须显式点名 `FeatAnnotationProcessor`。
- `feat.yaml` 必须在编译期就能读到，放在 `src/main/resources`。
- 注解处理器会重写 `META-INF/services/tech.smartboot.feat.cloud.CloudService`，别手工维护；shade 时要合并该文件。

## 2.6 两端异步：直接用 Feat 的能力

Ferry 不另造异步框架，只把两端的 Future 串起来。

### 服务端（收请求）

| 场景 | Feat API |
|---|---|
| 普通请求 | `RouterHandler#handle(Context, CompletableFuture<Void>)` |
| 流式响应 | 直接 `request.getResponse().write` + `flush`（自己控制提交时机） |
| 请求体 | `AsyncBodyReadUpgrade` |

### 客户端（调上游）

| 场景 | Feat API |
|---|---|
| 非流式 | `ChatModel#chat(messages, tools)` → `CompletableFuture<ChatResponse>` |
| 流式 | `ChatModel#chatStream(messages, tools, listener)` |
| 连接参数 | `ChatOptions#baseUrl/apiKey/model/httpOptions` |
| 其他参数 | `ChatOptions#extraBody` |
| 失败 | Future 异常完成 / `ChatStreamListener#onError`；未提交响应头时可换下一个上游 |

### 三条边界

1. **不要在 Future 链上 `.get()`**：AIO 事件线程被阻塞，卡住的是这条线程上所有连接；
2. **不要攒够整包再写**：流式首字延迟会直接爆炸；
3. **每个 Future 都要兜底**：异步链上抛出的异常不会自己冒出来，漏了就是请求永远挂起。

### 上游 I/O 线程组

feat-core 的 `HttpClient` 默认会为每个客户端自建 `AsynchronousChannelGroup`——**等于每条上游连接一组线程**，
几百并发就 `unable to create new native thread`。`ChatModel` 每请求新建客户端，这个坑一定会踩到。

Ferry 的做法（`provider/UpstreamIo`）：所有上游共享一个 group，线程数 = `max(4, cores * 2)`，
通过 `ChatOptions#httpOptions` 注入，顺带设 connect / idle 超时与单客户端连接上限。
连接复用做不了——`Provider#createRequest` 的新建行为在 feat-ai 内部（[09 §9.4](09-roadmap.md)）。

---

**相关文档**：[01 总体架构](01-architecture.md) ｜ [04 流式代理](04-streaming.md) ｜ [ADR-0002](adr/0002-data-plane-router.md)

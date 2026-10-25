# 02 · 服务端：基于 Feat Cloud

> [Ferry 文档](README.md) › 服务端
>
> 上一篇：[01 总体架构](01-architecture.md) ｜ 下一篇：[03 Provider 对接](03-provider.md)

Ferry 的进程、路由、Bean 全部交给 [Feat Cloud](https://gitee.com/smartboot/feat)。这一篇只讲"怎么用"，不讲框架原理。

## 2.1 装配

`Ferry.start(config)` 是唯一的装配入口，测试也走它——测的就是线上跑的东西。

```java
HttpServer server = FeatCloud.cloudServer(opt -> {
    opt.setPackages("tech.smartboot.ferry");   // 扫描 @Controller / @Bean
});

server.listen();                                // 监听地址来自 feat.yaml 的 server 段
```

配置快照不走外部注入：`FerryConfig` 自身就是 `@Bean(value = "config", order = 0)`，路径由
`@Value` 从 feat.yaml 的 `ferry.config` 编译期烘入（默认 `conf/ferry.yaml`），运行期可用系统属性
`ferry.config` 或环境变量 `FERRY_CONFIG` 覆盖。装载在 `@PostConstruct` 里完成——`order=0`
先于数据面（默认 order=127）的 `@PostConstruct`，所以 buildRouter 读到的一定是已装载的快照
（顺序错了也不会静默：getter 有未装载守卫，直接启动失败）。

数据面对象链（`Forwarder` → 路由表）在 `GatewayController` 自己身上组装：
类级 `@Bean` 声明 Bean，`@Autowired` 注入配置快照与转发引擎，`@PostConstruct` 组装并注册路由
（见 §2.2）。监听参数在 feat.yaml 的 `server` 段配置（`port` / `host`），
编译期由 feat-cloud-aot 烘进 `FeatApplication`；测试用 `Ferry.start(port)` 注入端口
（避开 feat.yaml 的常驻端口），配置各自写临时文件后用系统属性 `ferry.config` 指过去。

两条硬规则：

1. `@Autowired` 按**字段名**注入，Bean 名（`@Bean` 的 value / 方法名）必须和字段名一致；
2. `FeatCloud.cloudServer()` 内部已经调过 `server.httpHandler(router)`，**不能再包一层 handler**。

关停钩子只做追加，不覆盖 FeatCloud 自己注册的 `application.destroy()`——覆盖了就不会释放容器。

## 2.2 数据面入口：`@Bean` 类 + 内部路由表

```java
@Bean
public final class ChatRoute implements RouterHandler {

    @Autowired
    private FerryConfig config;                // 配置快照 Bean：FerryConfig 自带 @Bean("config")

    @Autowired
    private Forwarder forwarder;                   // @Bean 单例：跨路由表存活
    private volatile Router router;            // 内部路由表，变更时整表替换

    @PostConstruct
    void init() {                              // 字段注入完成后注册路由
        this.router = buildRouter();
    }

    private Router buildRouter() {
        Router router = new Router();
        for (ModelApiConfig api : config.modelApis()) {
            ApiRoute route = new ApiRoute(proxy, api);     // 一个模型 API 一个子路由
            String prefix = api.basePath();                 // "" 或 "/internal"
            for (String endpoint : OPENAI_ENDPOINTS) {      // /v1/chat/completions 等
                router.route(prefix + endpoint, route);
            }
        }
        router.route("/*", UnknownRoute.INSTANCE);          // 兜底：OpenAI 风格 404
        return router;
    }

    // ChatRoute 只是 Router 的代理包装：Router 内部 match 并分发，这里原样转交
    @Override
    public void handle(Context ctx, CompletableFuture<Void> future) {
        router.handle(ctx, future);
    }

    @Override
    public void onClose(HttpEndpoint request) {
        proxy.onConnectionClose(request);      // 连接级的，不走路由表
    }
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

要点：

1. **三层职责切分**：`ChatRoute` 是内部 Router 的**代理包装**——每个回调转交给
   Router，由它内部 match 并分发，自身零业务逻辑；`ApiRoute` 是模型 API 内的路由逻辑
   （消费者 apiKey 鉴权 + 端点分发 + 请求体 model 精确匹配，选好候选链）；
   `Forwarder` 是纯转发引擎（上游调用、写回、失败降级）；
   `ApiRoute` 内部又分两段时序：**只看请求头的校验（鉴权 / 端点 / 方法）全部在
   `onHeaderComplete` 裁决**——在这里写响应并 close 的话框架就不会再读 body、
   也不会回调 `handle`，非法请求连 body 都不收；`handle` 只做 body 解析与转发；
2. base-path 在装配期注册成 Router 的精确路由，尾挂一条 `/*` 兜底
   （打错的 URL 回 OpenAI 风格 404，而不是框架默认 404 页）。
   **路由变更（M2 热加载）时重新 build 一个 Router 替换 `volatile router` 即可**——
   在途请求持着旧子路由的引用自然收尾；`Forwarder`（连接级在途状态）跨路由表存活，不受换代影响；
3. `feat-cloud-aot` 在编译期把 `dataPlane()` 的返回值注册成路由处理器
   （`router.route("/*", bean.dataPlane())`），`ChatRoute` 因此成为 `serverHandler`，
   `onHeaderComplete` / `handle` / `onClose` 全派发到它——返回普通方法的控制器只有
   `handle()`，"客户端断开 → 停止写回"直接失效。完整分析见
   [ADR-0002](adr/0002-data-plane-router.md)；
4. 容器的阶段顺序（编译期生成）：实例化 Bean → `autowired` 字段注入 →
   `postConstruct` 初始化 → `router` 注册路由——所以 `dataPlane()` 被调用时
   `chatRoute` 一定完成了 `@PostConstruct`，这也是对象链组装放进 `init()`
   而不是构造器的原因（构造器执行时 `@Autowired` 字段还没注入）。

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
| 通用 | `HttpClient#post(uri)`（按 service 池化）→ `header` + `postJson` |
| 流式接收 | `HttpRest#onResponseBody(Stream)`，逐网络 chunk 回调原始字节（gzip 已透明解压） |
| 终态 | `submit()` 的 `CompletableFuture`：传输层异常完成；正常收尾由 `end=true` 先行 |
| 失败 | Future 异常完成 / 非 200 错误体收完；未提交响应头时可换下一个上游 |

### 三条边界

1. **不要在 Future 链上 `.get()`**：AIO 事件线程被阻塞，卡住的是这条线程上所有连接；
2. **不要攒够整包再写**：流式首字延迟会直接爆炸；
3. **每个 Future 都要兜底**：异步链上抛出的异常不会自己冒出来，漏了就是请求永远挂起。

### 上游 I/O 线程组

feat-core 的 `HttpClient` 默认会为每个客户端自建 `AsynchronousChannelGroup`——**等于每条上游连接一组线程**，
几百并发就 `unable to create new native thread`。客户端实例一多这个坑一定会踩到。

Ferry 的做法（`provider/UpstreamIo` + `provider/ServiceRegistry` 按 service 持池化连接）：所有上游共享一个
group，线程数 = `max(4, cores * 2)`；每个 service 一个 `ServiceConnection`（配置 + 池化 `HttpClient`），
连接跨请求复用，`max-concurrency` 即该 service 的连接数上限（[ADR-0008](adr/0008-transparent-body-forwarding.md)）。

---

**相关文档**：[01 总体架构](01-architecture.md) ｜ [04 流式代理](04-streaming.md) ｜ [ADR-0002](adr/0002-data-plane-router.md)

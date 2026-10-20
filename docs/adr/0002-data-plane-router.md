# ADR-0002：数据面入口返回 RouterHandler，而不是在控制器里直接处理

- 状态：已接受（`/*` 写法待 Feat 支持）
- 日期：2026-10
- 相关：[02 服务端](../02-server.md) ｜ [04 流式代理](../04-streaming.md)

## 背景

`/v1/chat/completions` 这类转发端点有一条铁律：**客户端断开时必须立刻取消上游请求**，否则模型继续生成、token 继续计费。

Feat Cloud 里，请求最终交给一个 `RouterHandler`。`Router.onHeaderComplete` 命中路由后会执行：

```java
request.setServerHandler(命中处理器);
```

连接关闭时，框架回调的是 `serverHandler.onClose(...)`。所以"谁成为 serverHandler"，决定了我们能不能感知断连。

## 决策

**Controller 里声明一条通配路由 `@RequestMapping("/*")`，方法返回 `RouterHandler` 实例；由该实例在 `handle()` 里动态决定模型路由。**

```java
@Controller
public class GatewayController {
    @RequestMapping("/*")
    public RouterHandler dataPlane() {
        return new ChatRoute(configStore, chatProxy);
    }
}
```

纯请求-响应端点（`/v1/models`、`/admin/*`、`/metrics`）仍然直接返回字符串，不需要 `RouterHandler`。

## 为什么这样能拿到 onClose

方法返回 `RouterHandler` 时，框架把这个实例设成 `serverHandler`，`onClose` 自然回调到我们的实现。
如果方法返回 `void` / `String`，框架会生成一个**只实现 `handle()` 的匿名 `RouterHandler`**，`onClose` 走接口默认空实现——断连取消就没了。

想绕过这个替换，逐条试过都不行：

| 尝试 | 结果 |
|---|---|
| 覆写 `Router.onHeaderComplete` | `Router` 是 `final` |
| 拿到 `Router` 内部的处理器 | `RouterHandlerImpl` 是包级私有 |
| 用 `Interceptor` 兜住 | `Interceptor` 没有 `onClose` |
| `cloudServer()` 之后二次 `httpHandler()` | 抛 `IllegalStateException` |
| 绕开 `FeatCloud` 自己装配 | `ApplicationContext` 构造器包级私有 |

唯一还留着 `onClose` 覆写点的，是 **`RouterHandler` 接口的默认方法**。

## 当前限制

**Feat Cloud 目前不支持控制器方法返回 `RouterHandler`**（后续版本支持）。

在支持之前，M1 用等价兜底：`@Bean` 方法里拿 `Router`，显式注册已知数据面路径。

```java
@Bean
public ChatRoute dataPlaneFallback(Router router, ConfigStore store, ChatProxy proxy) {
    ChatRoute route = new ChatRoute(store, proxy);
    router.route("/v1/chat/completions", "POST", route);
    router.route("/v1/completions", "POST", route);
    router.route("/v1/embeddings", "POST", route);
    return route;
}
```

两者**语义完全一致**（都是让 `ChatRoute` 成为 `serverHandler`），区别只在注册方式：兜底要逐条列路径，`/*` 一劳永逸。

切换条件：Feat 发布支持后，删除 `@Bean`，改为 `/*`，跑一遍现有集成测试，行为不变才算完成。

## 后果

**好处**

- 断连取消能力完整，直接决定成本是否可控；
- 数据面入口收敛成一条路由，新增端点（`/v1/embeddings`、未来的 `/v1/audio/*`）不用改注册代码；
- `ChatRoute` 只依赖 `feat-core` 与 `core` 包，可脱离 Feat Cloud 单测。

**代价**

- `/*` 的匹配优先级需要验证，不能吞掉 `/v1/models`、`/admin/*`、`/metrics`（见 [02 §2.2](../02-server.md)）；
- 在 Feat 支持之前，要维护一段临时的 `router.route` 兜底代码。

## 替代方案

**控制器直接处理（返回 `void` / `String`）**：代码最统一，但失去 `onClose`，断连后上游继续跑、继续计费。**不可接受**。

**长期手工 `router.route` 注册**：能拿到 `onClose`，但每加一个端点都要改注册代码，而且路由不是编译期声明的，路径写错只能在运行期发现。作为过渡可以，不作为终态。

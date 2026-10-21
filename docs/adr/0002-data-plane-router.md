# ADR-0002：数据面入口返回 RouterHandler，而不是在控制器里直接处理

- 状态：已接受（Feat 2.4.3 起支持，`/*` 可直接落地）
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

## Feat 侧支持（2.4.3+）

Feat 2.4.3 已支持控制器方法返回 `RouterHandler`。`feat-cloud-aot` 的 `ControllerSerializer` 把它
识别成一种独立的返回类型（`RETURN_TYPE_ROUTER_HANDLER`），生成的不再是匿名处理器，而是：

```java
router.route("/*", bean.dataPlane());
```

（方法上声明了 `method = RequestMethod.POST` 时，第二个参数会多一个 `new String[]{"POST"}`。）

也就是**把工厂方法的返回值直接注册成路由处理器**。于是 `serverHandler` 就是这个实例，
`onHeaderComplete` / `handle` / `onClose` 全部派发到它，断连取消完整可用。

带来两条编译期约束：

| 约束 | 原因 |
|---|---|
| 工厂方法**不能有参数** | 注册阶段只执行一次 `bean.xxx()`，此时没有 `Context` 可传；带参直接编译失败 |
| 返回值必须是**无状态单例** | 一次实例化、所有连接共享；按请求变化的状态只能放在 `handle()` 局部变量或 `Context` 里 |

匹配优先级也已按代码确认：`NodePath.match` 先查 `exactPaths`，未命中才遍历 `patternPaths`，
所以 `/v1/models`、`/admin/*`、`/metrics` 这类精确路由不会被 `/*` 吞掉。

M1 之前准备的 `@Bean` + `router.route` 兜底（逐条注册 `/v1/chat/completions` 等）**不再需要**：

```java
// 已废弃：Feat 2.4.3 之前的历史写法，仅作记录
@Bean
public ChatRoute dataPlaneFallback(Router router, ConfigStore store, ChatProxy proxy) {
    ChatRoute route = new ChatRoute(store, proxy);
    router.route("/v1/chat/completions", "POST", route);
    return route;
}
```

## 后果

**好处**

- 断连取消能力完整，直接决定成本是否可控；
- 数据面入口收敛成一条路由，新增端点（`/v1/embeddings`、未来的 `/v1/audio/*`）不用改注册代码；
- `ChatRoute` 只依赖 `feat-core` 与 `core` 包，可脱离 Feat Cloud 单测。

**代价**

- `/*` 的优先级虽已确认"精确优先"，仍要用一条集成测试钉住：新增精确端点后回归 `/v1/models`、`/admin/*`；
- "工厂方法无参 + 返回单例"这两条约束写错了不会报错，只会串请求状态——编译期拦一条，评审拦另一条。

## 替代方案

**控制器直接处理（返回 `void` / `String`）**：代码最统一，但失去 `onClose`，断连后上游继续跑、继续计费。**不可接受**。

**手工 `router.route` 注册**：能拿到 `onClose`，但每加一个端点都要改注册代码，而且路由不是编译期声明的，路径写错只能在运行期发现。只在 Feat 2.4.3 之前作为过渡，现已不采用。

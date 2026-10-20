# ADR-0002：数据面入口用 RouterHandler，不用 @Controller

- 状态：已接受
- 日期：2026-10
- 相关：[02 服务端](../02-server.md) ｜ [04 流式代理](../04-streaming.md)

## 背景

`/v1/chat/completions` 这类转发端点有一条铁律：**客户端断开时必须立刻取消上游请求**，否则模型继续生成、token 继续计费。

Feat Cloud 提供两种注册路由的方式：

- `@Controller` + `@RequestMapping`：声明式，编译期生成路由；
- `router.route(path, method, RouterHandler)`：手工注册处理器。

看起来注解更优雅，但注解路由拿不到 `onClose`。

## 决策

**转发端点必须用 `RouterHandler` 手工注册；纯请求-响应端点用注解。**

判断标准：**这个接口需不需要知道连接什么时候断。**

## 证据链

Feat 的连接关闭派发是：

```
SESSION_CLOSED → request.getServerHandler().onClose(request)
```

而 `Router.onHeaderComplete` 在命中路由后会执行：

```java
request.setServerHandler(命中处理器);
```

于是 `onClose` 落到**注解生成的匿名 `RouterHandler`** 上——它只实现了 `handle()`，`onClose` 走接口默认空实现。

想绕过这个替换，逐条试过都不行：

| 尝试 | 结果 |
|---|---|
| 覆写 `Router.onHeaderComplete` | `Router` 是 `final` |
| 拿到 `Router` 内部的处理器 | `RouterHandlerImpl` 是包级私有 |
| 用 `Interceptor` 兜住 | `Interceptor` 没有 `onClose` |
| `cloudServer()` 之后二次 `httpHandler()` | 抛 `IllegalStateException` |
| 绕开 `FeatCloud` 自己装配 | `ApplicationContext` 构造器包级私有 |

唯一还留着 `onClose` 覆写点的，是 **`RouterHandler` 接口的默认方法**。

## 后果

**好处**

- 断连取消能力完整，直接决定成本是否可控；
- 数据面与框架解耦，`ChatRoute` 只依赖 `feat-core`，单测容易；
- 注册动作仍收在一个 `@Controller` 类里（用 `@Bean` 拿到 `Router`），结构不乱。

**代价**

- 路由有两套写法，新人会问"为什么这里不用注解"——本文就是答案；
- 路由不是编译期生成的，`router.route` 的路径拼错只能在启动/运行期发现，需要单测覆盖。

## 替代方案

**全部用 `@Controller`**：代码统一、路由编译期校验，但失去 `onClose`，断连后上游继续跑。**不可接受**。

**等 Feat 支持 `onClose` 回调再统一**：已在 [09 §9.4](../09-roadmap.md) 提为上游待办，合入前不能等。

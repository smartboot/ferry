# ADR-0005：端到端使用 Feat 原生异步（server CompletableFuture + client submit/onSSE）

- 状态：已接受
- 日期：2026-10
- 相关：[02 服务端](../02-server.md) ｜ [04 流式代理](../04-streaming.md)

## 背景

Feat 的异步能力在**两端都有**：

- 服务端：`RouterHandler#handle(Context, CompletableFuture<Void>)`、Feat Cloud 的 `AsyncResponse`、SSE 的 `SSEUpgrade` / `SseEmitter`；
- 客户端：`HttpRest#submit()` 返回 `CompletableFuture<HttpResponse>`，`onResponseBody(Stream)` / `onSSE(...)` 提供回调。

也就是说，异步这条链本来就是通的。真正的问题在中间：很多网关实现会在服务端用异步接收、在转发时却 `submit().get()` 等结果，
或者在插件里用同步 JDBC / 同步 HTTP 客户端——**一次阻塞就把 Feat 两端的异步能力全部作废**。

Feat 跑在 smart-socket 的 AIO 事件线程上，线程数固定（核数级别），与连接数无关。
在事件线程上阻塞一次，卡住的不是当前请求，而是这条线程上挂着的所有连接。

## 决策

**服务端用 Feat 的 `CompletableFuture` / `AsyncResponse` / `SSEUpgrade`，客户端用 `submit()` / `onSSE` / `onResponseBody`，
两者用 `thenAccept` / `whenComplete` 直接串联；不引入自建线程池、Reactor 或额外队列。**

```java
httpRest.submit()
    .thenAccept(resp -> writeTo(request.getResponse(), resp))
    .whenComplete((v, err) -> {
        if (err != null) { writeError(request.getResponse(), err); }
        future.complete(null);        // 服务端 future 收尾
    });
```

```java
request.upgrade(new SSEUpgrade() {
    @Override
    public void onOpen(SseEmitter emitter) {
        httpRest.onSSE(resp -> true, sse ->
            sse.onData(event -> emitter.send(event.getData())));
    }
});
```

## 边界规则

1. **不要在 Future 链上 `.get()` / `.join()` / `sleep`**——阻塞的是整条事件线程；
2. **流式不能用 `submit()`**：它等整包，首字延迟会从毫秒变成秒，流式只能走 `onSSE` / `onResponseBody`；
3. **取消要传导**：`onClose` / `future` 取消 → `HttpRest#close()`，不能只丢引用；
4. **每个 Future 都要兜底**：`whenComplete` / `exceptionally`，漏一个就是请求永远挂起；
5. **需要阻塞的插件**（同步 JDBC、第三方审核 SDK）走 `FerryExecutors.blocking()`，再把结果接回 Future 链，
   耗时计入 `ferry_blocking_offload_seconds`。

## 后果

**好处**

- 线程数与连接数解耦：1000 并发流式不会创建 1000 个线程（demo 已验证）；
- 与 Feat 模型一致，没有第二套并发抽象要维护；
- 上下游的背压、取消、超时都能挂在同一条 Future 链上。

**代价**

- 栈不连续：调试要跨回调，异常必须显式传递；
- 编排复杂时容易写成嵌套回调，要用 `thenCompose` 串而不是嵌；
- 阻塞型插件要额外写 offload 包装，比同步写法啰嗦。

## 替代方案

**同步阻塞（每请求一线程）**：写法最简单，但 1000 并发就是 1000 个线程，而且与 Feat 的 AIO 模型冲突。放弃。

**自建响应式框架（Reactor / RxJava）**：表达力强，但 Feat 不是响应式栈，两套模型混用会让线程切换与异常传播更难推理。放弃。

## 验收

| 手段 | 判据 |
|---|---|
| 线程数监控 | 1000 并发下事件线程数不随连接数增长 |
| JFR / 栈采样 | 事件线程不出现 `WAITING` 于 socket read / DB |
| `ferry_blocking_offload_seconds` | 持续偏高说明有插件在偷偷阻塞 |
| 在途计数 | 压测结束 `future` 未完成数归零 |

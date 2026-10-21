# 04 · 流式代理

> [Ferry 文档](README.md) › 流式
>
> 上一篇：[03 Provider 对接](03-provider.md) ｜ 下一篇：[05 路由与容灾](05-routing.md)

流式是这类产品最容易翻车的地方：延迟敏感、生命周期长、状态多、还牵着钱。单独立一篇。

## 4.1 四条铁律

1. **零缓冲**：上游每个 chunk 立刻写下游并 flush；
2. **断连止损**：客户端断开 → 立即停止写回（M1 因 `ChatModel` 没有取消句柄，无法停掉上游，见 §4.4）；
3. **未提交响应头才能降级**：一旦开始写 body，只能断开，不能改状态码；
4. **计量异步**：请求线程只入队，落盘在独立线程，队列满则丢弃并计数，不反压转发。

## 4.2 零缓冲

任何"先收完再发"都会把首字延迟从 300ms 变成 8s。M1 两端的分工：

| 位置 | API | 用法 |
|---|---|---|
| 上游 | `ChatModel#chatStream(messages, tools, listener)` | Feat 负责切 SSE 帧，网关拿到 `onStreamResponse` 的文本增量 |
| 下游 | `HttpResponse#write` + `flush` | 每个增量立刻包成一条 OpenAI chunk 写回 |

```java
model.chatStream(messages, null, new ChatStreamListener() {
    @Override
    public void onStreamResponse(String content) {
        writeDelta("content", content);       // 立刻 write + flush
    }

    @Override
    public void onReasoning(String content) {
        writeDelta("reasoning_content", content);
    }

    @Override
    public void onCompletion(ChatResponse response) {
        writeFinish(response);                // finish 帧 + [DONE]
    }
});
```

禁止在中间做 gzip、禁止攒批、禁止等 `[DONE]` 再回。

**写入必须是非阻塞的**：回调里只往写缓冲里放字节，不放完就 sleep，也不在回调里等任何 IO。
缓冲涨到水位就按 §4.3 处理——暂停读上游或断开，而不是让写线程卡住。
每个回调链都要有 `exceptionally` 兜底，否则一次上游异常就会让这条流永远挂起（[ADR-0005](adr/0005-async-end-to-end.md)）。

## 4.3 背压

demo 的已知限制之一是"无背压"，Ferry 必须补：

| 水位 | 动作 |
|---|---|
| 低水位（默认 128KB） | 正常转发 |
| 高水位（默认 256KB） | 暂停读上游 |
| 硬上限（默认 1MB）或写超时 30s | 断开客户端，计 `ferry_stream_backpressure_drop_total` |

LLM 流式场景下，慢客户端拖死网关是典型事故——**必须有无条件断开的硬上限**，不能只靠"暂停"。

## 4.4 断连止损

```java
@Override
public void onClose(HttpEndpoint endpoint) {
    proxy.onConnectionClose(endpoint);   // 停止写回、释放在途记录
}
```

**M1 的缺口**：`ChatModel` 不暴露底层的 `HttpRest`，客户端断开后网关只能停止写回，
上游仍会把这次回答生成完——费用照付。这不是正确性问题，但直接决定成本是否可控。

要真正取消，需要 Feat 给 `ChatModel` 一个可取消句柄（例如 `chatStream` 返回可 `close()` 的
`StreamHandle`，或在 `ChatStreamListener` 之外暴露请求对象）。已登记为
[09 §9.4](09-roadmap.md) 的上游需求；补齐后 `onConnectionClose` 只需多调一次 `close()`。

注意 [02 §2.3](02-server.md) 的细节：**断开这条路径不要 `complete()` future**。

## 4.5 usage 与中断计费

| 情况 | 处理 |
|---|---|
| 厂商支持 `stream_options.include_usage` | 网关自动注入，读最后一帧 |
| 厂商不支持 | 按输出字节估算，日志标 `estimated=true` |
| 客户端中途断开 | 按已输出内容估算完成 token，记 `status=499`，**照常计费** |
| 上游报错 | 已输出部分按实际计费，错误码归一化 |

不记 499 的话，"用户关页面"会被算成 0 消耗，成本核算永远是错的。

## 4.6 超时

| 超时 | 默认 | 说明 |
|---|---|---|
| connect | 3s | 建连 |
| first-byte | 60s | 推理模型需放宽 |
| idle | 300s | 下游静默上限，低于上游会切断长回答 |
| total | 600s | 整体上限 |

`idle` 必须大于上游的最长静默时间，否则长回答会被网关自己掐断——这是配置事故的高发区。

## 4.7 保真：现状与目标

客户端要的是 OpenAI 格式的 chunk，里面有 `id`、`model`、`delta.role`、`delta.tool_calls`、`finish_reason`、`usage`，
而 `ChatStreamListener` 只给文本增量。

**M1 采用：`ChatModel#chatStream` + 网关重组 chunk**

```java
model.chatStream(messages, null, new ChatStreamListener() {
    @Override
    public void onStreamResponse(String content) {
        writeChunk(delta("content", content));       // id/model/created 由网关生成
    }
});
```

网关补齐 `id` / `object` / `created` / `model`，`finish_reason` 按有无 `tool_calls` 推断。
**代价**：`usage` 帧拿不到（`choices: []` 被解析器丢弃），`delta.tool_calls` 增量不转发。

**目标形态：给 feat-ai 提 PR**

把解析结果从 `String` 提升为结构化 `ChatChunk`，新增回调：

```java
default void onChunk(ChatChunk chunk) { }
```

合入后网关直接转发 chunk，重组逻辑退化为兜底。取舍与背景见 [ADR-0003](adr/0003-streaming-fidelity.md)、
[ADR-0006](adr/0006-chatmodel-data-plane.md)。

## 4.8 验收

| 项 | 标准 |
|---|---|
| 首字 | 单连接附加 TTFT < 15ms |
| 结束 | 客户端能收到 `finish_reason` 与 `[DONE]` |
| 断开 | 断开后立即停止写回；**上游取消**待 Feat 提供可取消句柄（§4.4） |
| 计量 | 非流式 usage 可用；流式待 Feat 回填（M3） |
| 内存 | 1000 并发流式，堆增长 < 50MB |

---

**相关文档**：[02 服务端](02-server.md) ｜ [05 路由与容灾](05-routing.md) ｜ [ADR-0003](adr/0003-streaming-fidelity.md)

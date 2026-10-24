# 04 · 流式代理

> [Ferry 文档](README.md) › 流式
>
> 上一篇：[03 Provider 对接](03-provider.md) ｜ 下一篇：[05 路由与容灾](05-routing.md)

流式是这类产品最容易翻车的地方：延迟敏感、生命周期长、状态多、还牵着钱。单独立一篇。

## 4.1 四条铁律

1. **零缓冲**：上游每个增量立刻写下游并 flush；
2. **断连止损**：客户端断开 → 立即停止写回（`ChatModel` 没有取消句柄，停不掉上游，见 §4.4）；
3. **未提交响应头才能降级**：一旦开始写 body，只能发错误事件或断开，不能改状态码；
4. **回调用候选序号隔离**：降级后旧上游的迟到回调必须丢弃。

## 4.2 零缓冲

任何"先收完再发"都会把首字延迟从 300ms 变成 8s。两端的分工：

| 位置 | API | 用法 |
|---|---|---|
| 上游 | `ChatModel#chatStream(messages, tools, listener)` | feat-ai 切 SSE 帧，网关拿 `onStreamResponse` 的文本增量 |
| 下游 | `HttpResponse#write` + `flush` | 每个增量立刻包成一条 OpenAI chunk 写回 |

```java
model.chatStream(messages, null, new ChatStreamListener() {
    @Override
    public void onStreamResponse(String content) { writeDelta(ctx, "content", content); }

    @Override
    public void onReasoning(String content) { writeDelta(ctx, "reasoning_content", content); }

    @Override
    public void onCompletion(ChatResponse response) { finishStream(ctx, response); }
});
```

禁止 gzip、禁止攒批、禁止等 `[DONE]` 再回。首次写之前先提交响应头（200 + `text/event-stream`），
之后每个增量只写 body 并 flush，不再改头。

## 4.3 背压（未实现）

现在没有背压：写失败 / 连接断开就停，不做水位控制。
feat-core 的 `HttpResponse` 没有 `isWritable`、`HttpRest` 没有 `pause`/`resume`，
"高水位暂停读上游"写不出来（[10 Q3](10-open-questions.md)）。

慢客户端拖死网关是典型事故，M2 必须补一条**无条件断开的硬上限**，不能只靠"暂停"。

## 4.4 断连止损

```java
@Override
public void onClose(HttpEndpoint endpoint) {
    proxy.onConnectionClose(endpoint);   // 停止写回、释放在途记录
}
```

**缺口**：`ChatModel` 不暴露底层的 `HttpRest`，客户端断开后网关只能停止写回，
上游仍会把这次回答生成完——费用照付。这不是正确性问题，但直接决定成本是否可控。

要真正取消，需要 Feat 给 `ChatModel` 一个可取消句柄（例如 `chatStream` 返回可 `close()` 的
`StreamHandle`）。已登记为 [09 §9.4](09-roadmap.md) 第 5 条；补齐后 `onConnectionClose` 只需多调一次 `close()`。

注意 [02 §2.3](02-server.md) 的细节：**断开这条路径不要 `complete()` future**。

## 4.5 usage

| 情况 | 现状 |
|---|---|
| 非流式 | **拿不到**：`OpenAiProvider#parseResponse` 只取 `choices[0].message`，不解析顶层 `usage`（`FeatAiBoundaryTest` 已钉成断言） |
| 流式 | **拿不到**：usage 帧是 `choices: []`，被 feat-ai 的流式解析丢弃；网关也不注入 `stream_options.include_usage`（注入了也读不到） |
| 估算 / 断合计费 | M3 计量时再定，见 [06 §6.6](06-plugins-quota.md) |

## 4.6 超时

三项生效：

| 项 | 取值 | 说明 |
|---|---|---|
| connect | `min(services[].timeout, 5s)` | 建连 |
| idle | `services[].timeout`（默认 60s） | 读空闲上限 |
| first-token | `model-apis[].first-token-timeout`（默认 0 = 不启用） | 流式首字节 / 非流式响应到达的最大等待，超时走降级链；已提交响应头不打断 |

`idle` 必须大于上游的最长静默时间，否则长回答会被网关自己掐断——这是配置事故的高发区，
推理类模型要把 `timeout` 放宽（示例里 deepseek 用 120s）。total 超时暂未实现。
计时与切换的实现见 `ChatProxy` 的 `FIRST_BYTE_TIMER`，行为由 `FirstTokenTimeoutTest` 钉住。

## 4.7 保真：现状与目标

客户端要的是 OpenAI 格式的 chunk，里面有 `id`、`model`、`delta.role`、`delta.tool_calls`、
`finish_reason`、`usage`，而 `ChatStreamListener` 只给文本增量。

**现状：`ChatModel#chatStream` + 网关重组 chunk**。网关补齐 `id` / `object` / `created` / `model`，
`finish_reason` 按有无 `tool_calls` 推断。
**代价**：`usage` 帧拿不到，`delta.tool_calls` 增量不转发。

**目标形态：给 feat-ai 提 PR**，把解析结果从 `String` 提升为结构化 `ChatChunk`，新增回调：

```java
default void onChunk(ChatChunk chunk) { }
```

合入后网关直接转发 chunk，重组逻辑退化为兜底。取舍与背景见 [ADR-0003](adr/0003-streaming-fidelity.md)、
[ADR-0006](adr/0006-chatmodel-data-plane.md)。

## 4.8 验收

| 项 | 标准 |
|---|---|
| 首字 | 单连接附加 TTFT < 15ms（同机 mock 口径） |
| 结束 | 客户端能收到 `finish_reason` 与 `[DONE]` |
| 断开 | 断开后立即停止写回；**上游取消**待 Feat 提供可取消句柄（§4.4） |
| 计量 | 非流式 / 流式 usage 均待 Feat 回填（M3） |
| 内存 | 1000 并发流式，堆增长 < 50MB |

---

**相关文档**：[02 服务端](02-server.md) ｜ [05 路由与容灾](05-routing.md) ｜ [ADR-0003](adr/0003-streaming-fidelity.md)

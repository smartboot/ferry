# ADR-0003：流式主链路自建 StreamPublisher，同时推动上游加 onChunk

- 状态：被 [ADR-0006](0006-chatmodel-data-plane.md) 取代
- 日期：2026-10
- 相关：[03 Provider](../03-provider.md) ｜ [04 流式代理](../04-streaming.md)

## 背景

网关要回给客户端的是 OpenAI 格式的 chunk：

```json
{"id":"...","object":"chat.completion.chunk","model":"qwen-plus",
 "choices":[{"delta":{"content":"你"},"finish_reason":null}]}
```

里面有 `id`、`model`、`delta.role`、`delta.tool_calls`、`finish_reason`、`usage`。

而 Feat AI 的 `ChatStreamListener` 只暴露：

```java
void onStreamResponse(String content);
default void onReasoning(String content) { }
default void onCompletion(ChatResponse response) { }
```

**只有文本增量。** 上面那些字段在 `Provider.parseStreamResponse` 内部被消费掉了，回调里拿不到。

## 决策

流式主链路**不使用** `ChatModel#chatStream`：

1. 只用 `Provider.createRequest(...)` 拿 `HttpRest`；
2. 自己挂 `onResponseBody(Stream)`，按协议解析字节流；
3. 按 OpenAI chunk 结构原样写给客户端。

同时向上游提 PR，给 `ChatStreamListener` 增加：

```java
default void onChunk(ChatChunk chunk) { }
```

## 后果

**好处**

- 零语义损失：`finish_reason`、`usage`、`tool_calls`、`id` 全部保留；
- function calling 可用，SDK 能正常结束流；
- 计量精度不再依赖估算。

**代价**

- 每个协议要维护一份流式解析（OpenAI 一份、Anthropic 一份）；
- 上游协议变更时，解析代码要跟着改；
- 与 `ChatModel` 的两套用法并存，需要在文档里讲清楚边界（[03 §3.7](../03-provider.md)）。

## 缓解

- 解析器单独成类、单测覆盖真实报文样本；
- `onChunk` 合入后，`StreamPublisher` 退化为薄封装，解析代码删除；
- 在 [09 §9.4](../09-roadmap.md) 登记为上游待办，M1 就提。

## 替代方案

**用 `ChatModel#chatStream` + 自己拼 chunk**：拿不到 `tool_calls` 和 `finish_reason`，拼出来的流是"假"的，客户端 function calling 直接废掉。**不可接受**。

**完全透传、不做归一化**：性能最好，但不同厂商协议不同，客户端无法统一接入，等于放弃了网关的核心价值。

# ADR-0006：数据面统一使用 FeatAI 的 ChatModel 调用上游

- 状态：被 [ADR-0008](0008-transparent-body-forwarding.md) 取代
- 日期：2026-10
- 相关：[03 Provider](../03-provider.md) ｜ [04 流式代理](../04-streaming.md) ｜ 取代：[ADR-0003](0003-streaming-fidelity.md)

## 背景

M1 最初为了"字节级保真"，数据面停在 feat-ai 的适配层（`Provider#createRequest` → `HttpRest`），
自己挂 `onResponseBody` 转发字节。这样能拿到全部字段，但代价是 Ferry 里出现了第二套"调用模型"的路径：
路由、超时、鉴权、协议形态各配一半，Feat 的 `ChatModel` 反而成了摆设。

产品目标是用 Ferry 反向打磨 Feat——如果网关自己绕开 `ChatModel`，打磨就无从谈起。

## 决策

数据面所有上游调用统一走 `FeatAI.chatModel(...)`：

- 非流式：`ChatModel#chat(messages, tools)` → `ChatResponse`；
- 流式：`ChatModel#chatStream(messages, tools, listener)` → `onStreamResponse` / `onReasoning` / `onCompletion`；
- 请求参数：`ChatOptions`（base-url / api-key / model / httpOptions）+ `extraBody`；
- 消息：M1 只搬文本内容，经 feat-ai 的 `Message` 实体构造。

feat-ai 没给、但客户端需要的响应字段，由网关**在响应侧补齐**，而不是退到适配层另建请求。

## 后果

**好处**

- "调用模型"只有一条路径，与 Feat 的演进方向一致；
- 协议差异、SSE 切帧、鉴权、超时全部由 feat-ai 承担，Ferry 不再维护帧解析；
- Feat 的缺口会直接暴露在 Ferry 里，形成明确的需求输入。

**代价**

- 流式响应是网关重组的：`id` / `object` / `created` / `model` 自生成，`finish_reason` 按有无
  `tool_calls` 推断；`usage` 帧拿不到（`choices: []` 被解析器丢弃）；`delta.tool_calls` 增量不转发；
- 客户端断开后无法取消上游：`ChatModel` 不暴露 `HttpRest`，只能停止写回，上游仍会跑完（成本问题）；
- `Message` 实体缺 `tool_calls` / `tool_call_id` / 多模态 parts，M1 只能搬文本消息。

**配套**

- `FeatAiBoundaryTest` 把"usage 拿不到 / `ChatResponse` 装不下元数据"钉成断言：
  Feat 补齐后测试失败，提示删掉网关的补字段逻辑；
- 上述缺口全部登记在 [09 §9.4](../09-roadmap.md)，作为对 Feat 的需求。

## 替代方案

**停在 `Provider#createRequest` + 字节透传**（原 ADR-0003）：保真最好，但网关自己维护一套协议解析，
与"用 Feat 打磨 Feat"的目标冲突。已放弃。

**自己在网关里拼 OpenAI 响应体、只把 feat-ai 当 HTTP 客户端**：等于绕开 `ChatModel`，
回到第一条路，且会丢掉 feat-ai 的协议适配能力。不采用。

# 03 · 服务对接：基于 Feat AI

> [Ferry 文档](README.md) › 服务对接
>
> 上一篇：[02 服务端](02-server.md) ｜ 下一篇：[04 流式代理](04-streaming.md)

上游协议差异交给 [Feat AI](https://gitee.com/smartboot/feat) 的 `FeatAI.chatModel(...)`：
`ChatOptions` 负责连接与参数，`ChatModel` 负责发请求、收响应。Ferry 不拼上游 HTTP，也不解析上游 SSE。
选型过程见 [ADR-0006](adr/0006-chatmodel-data-plane.md)。

## 3.1 配置映射

```yaml
services:                       # 只管"怎么连"：连接信息 + 超时（对标阿里云"创建服务"）
  - name: qwen
    protocol: openai            # 当前只支持 openai
    base-url: https://dashscope.aliyuncs.com/compatible-mode/v1
    api-key: sk-demo-qwen
    timeout: 60s
    max-concurrency: 500

model-apis:                     # 提供哪些模型由模型条目的变体声明
  - name: chat
    models:
      - name: qwen-plus
        providers:
          - service: qwen       # 变体：服务 + 上游模型名 + 权重
            weight: 100
          - service: private
            model: qwen2-72b-instruct
            weight: 30
```

`base-url` 写到 `/chat/completions` 之前那一层，feat-ai 会自己拼端点。

一个候选 = 一个 `ChatModel`（模型名随候选变化，不能跨候选复用）：

```java
ChatModel model = FeatAI.chatModel(o -> o
        .baseUrl(service.baseUrl())
        .apiKey(service.apiKey())
        .model(candidate.upstreamModel())            // 路由改写后的真实模型名
        .httpOptions(UpstreamIo.tuning(service))    // 共享 I/O 线程组 + 超时 + 连接上限
        .extraBody(body -> body.putAll(extra)));     // messages 之外的参数原样透传

model.chat(messages, null);                          // 非流式
model.chatStream(messages, null, listener);          // 流式
```

## 3.2 协议

Feat AI 已内置：

| Provider | 协议 | 要点 |
|---|---|---|
| `OpenAiProvider` | OpenAI Chat Completions | 国内多数厂商兼容此协议，改 `base-url` 即可 |
| `AnthropicProvider` | Anthropic Messages | system 独立字段、`tool_use` content block、事件化 SSE |

Ferry 当前只放行 `protocol: openai`——请求体由 `Message` 按 OpenAI 结构生成，
Anthropic / Gemini 需要独立的消息体映射，属于 M2。在那之前配了别的 protocol 会直接启动失败，
不会出现"配了以为生效"。

## 3.3 新增一个厂商

实现 `Provider` 的三个抽象方法即可：

```java
public class GeminiProvider extends Provider {

    public GeminiProvider(ChatOptions options) { super(options); }

    @Override
    public HttpRest createRequest(List<Message> messages, boolean stream, List<Tool> tools) { ... }

    @Override
    public void parseStreamResponse(StreamContext ctx, SseEvent event, ChatStreamListener consumer) { ... }

    @Override
    public ChatResponse parseResponse(HttpResponse response) { ... }
}
```

**不需要改**路由、转发、写回——这正是用 feat-ai 而不是自研适配层的价值。

## 3.4 chatStream 的能力边界

`ChatStreamListener` 只暴露 `onStreamResponse(String)`、`onReasoning(String)`、`onCompletion(ChatResponse)`、
`onError(Throwable)`，没有原始 chunk 回调。所以流式响应是网关**重新组装**的，不是字节透传：

| 字段 | 来源 |
|---|---|
| `id` / `object` / `created` / `model` | 网关生成，整条流内保持不变 |
| `delta.content` / `delta.reasoning_content` | `onStreamResponse` / `onReasoning` 的文本增量 |
| `finish_reason` | 按 `onCompletion` 里有没有 `tool_calls` 推断 |
| `usage` | **拿不到**：usage 帧是 `choices: []`，`parseStreamResponse` 在这一步直接 return |
| `delta.tool_calls` | 不转发；`onCompletion` 里只有聚合后的结果 |

要恢复到"上游发什么、客户端收什么"，需要 Feat 提供带元数据的 chunk 回调（`onChunk(ChatChunk)`），
见 [09 §9.4](09-roadmap.md)。`ChatResponse` 也缺 `id` / `finish_reason`，所以网关从 `Ctx` 里自己补。
`FeatAiBoundaryTest` 把这几条钉成断言：**Feat 哪天补齐了，测试会先失败**，提醒可以删掉网关的补字段逻辑。

## 3.5 未知字段透传

网关不认识的新参数（`reasoning_effort`、厂商扩展的 `response_format` 等）不能丢：

- 入站：解析时保留原始 JSON，除 `messages` 外的未识别字段落入 `extraBody`；
- 出站：`ChatOptions.extraBody` 原样写回请求体；
- 已知字段走强类型，未知字段走透传，**宁可透传错，不可静默丢**。

## 3.6 消息范围：只搬文本

客户端 `messages[].content` 是字符串，或由 `{type:text}` 组成的数组，会经
`Message.ofSystem/ofUser/ofAssistant` 重建后交给 feat-ai。

`tool_calls`、`tool_call_id`、多模态图片 parts 暂不参与——`Message` 实体没有这些字段，硬塞会静默丢掉。
这是本期有意的收窄，不是"看起来支持其实丢了"；缺口登记在 [09 §9.4](09-roadmap.md) 第 6 条。

## 3.7 边界清单

| 边界 | 原因 | 何时补 |
|---|---|---|
| 只支持 `protocol: openai` | `Message` 按 OpenAI 结构生成，Anthropic 需独立消息体映射 | M2 |
| 只开 `/v1/chat/completions` | `ChatModel` 只拼 chat 端点，`completions` / `embeddings` 走它会打错地址 | 按需加独立调用 |
| 流式/非流式都没有 `usage` | 流式丢 `choices: []` 帧；非流式 `parseResponse` 不解析顶层 `usage` | M3 计量；等 Feat 回填 |
| 断连不取消上游 | `ChatModel` 没有可取消句柄 | 等 Feat；影响成本不影响正确性 |
| 连接不复用 | `createRequest` 内部每次新建 HttpClient | 共享线程组已挡住线程爆炸；复用待 feat-ai 暴露注入点 |

## 3.8 非 Chat 能力（M2+）

| 能力 | Feat AI 组件 | 备注 |
|---|---|---|
| Embedding | `EmbeddingModel` | `/v1/embeddings` 直接透传 + 计量 |
| 向量检索 | `VectorStore` | 语义缓存的 L2，见 [07](07-cache-guard.md) |
| 工具调用 | `McpServer` / `McpClient` | 见 [07](07-cache-guard.md) |

---

**相关文档**：[02 服务端](02-server.md) ｜ [04 流式代理](04-streaming.md) ｜ [ADR-0006](adr/0006-chatmodel-data-plane.md)

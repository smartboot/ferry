# 03 · Provider 对接：基于 Feat AI

> [Ferry 文档](README.md) › Provider
>
> 上一篇：[02 服务端](02-server.md) ｜ 下一篇：[04 流式代理](04-streaming.md)

上游协议差异交给 [Feat AI](https://gitee.com/smartboot/feat) 的 `ChatOptions` + `Provider`，Ferry 只做"把配置翻译成 ChatOptions"和"把字节搬回来"。

## 3.1 配置映射

```yaml
providers:
  - name: qwen
    spec: openai                 # 对应 specProvider
    base-url: https://dashscope.aliyuncs.com/compatible-mode/v1
    api-key: ${QWEN_API_KEY}
    model: qwen-plus
    timeout: 60s
    extra-body:                  # 厂商私有参数，原样透传
      enable_search: true
```

```java
ChatOptions options = new ChatOptions()
        .baseUrl(cfg.getBaseUrl())
        .apiKey(cfg.getApiKey())
        .model(cfg.getModel())
        .extraBody(o -> o.putAll(cfg.getExtraBody()))
        .specProvider(specFactory(cfg.getSpec()));   // openai / anthropic / gemini
```

`specFactory` 返回 `Function<ChatOptions, Provider>`，默认是 `OpenAiProvider::new`。

## 3.2 Provider 策略

Feat AI 已内置：

| Provider | 协议 | 要点 |
|---|---|---|
| `OpenAiProvider` | OpenAI Chat Completions | 国内多数厂商兼容此协议，改 `base-url` 即可 |
| `AnthropicProvider` | Anthropic Messages | system 独立字段、`tool_use` content block、事件化 SSE |

Ferry 需要补：`GeminiProvider`（`generateContent`）、`OllamaProvider`（`/api/chat`）。

## 3.3 新增一个厂商

实现 `Provider` 的三个抽象方法即可：

```java
public class GeminiProvider extends Provider {

    public GeminiProvider(ChatOptions options) { super(options); }

    @Override
    public HttpRest createRequest(List<Message> messages, boolean stream, List<Tool> tools) {
        // 组装 Gemini 的 generateContent 请求
    }

    @Override
    public void parseStreamResponse(StreamContext ctx, SseEvent event, ChatStreamListener consumer) {
        // 解析 Gemini 的流式帧（注意：网关主线不使用这个回调，见 04）
    }

    @Override
    public ChatResponse parseResponse(HttpResponse response) {
        // 非流式响应归一化为 ChatResponse
    }
}
```

**不需要改**路由、鉴权、计量、缓存、审计——这就是用 Feat AI 而不是自研适配层的价值。新增厂商的 PR 只碰 `ferry-provider/provider/` 一个目录。

## 3.4 流式保真的缺口

`ChatStreamListener` 只暴露 `onStreamResponse(String)`、`onReasoning(String)`、`onCompletion(ChatResponse)`：
**文本增量能拿到，原始 chunk 结构拿不到**——`finish_reason`、`usage`、`tool_calls` 增量在解析时被丢掉。

网关必须把这些字段原样回给客户端，所以流式主链路**不走** `ChatModel#chatStream`。两种解法见 [04 流式代理 §4.7](04-streaming.md)。

## 3.5 未知字段透传

网关不认识的新参数（`reasoning_effort`、厂商扩展的 `response_format` 等）不能丢：

- 入站：解析时保留原始 JSON，未识别字段落入 `extraBody`；
- 出站：`ChatOptions.extraBody` 原样写回请求体；
- 已知字段走强类型，未知字段走透传，**宁可透传错，不可静默丢**。

## 3.6 非 Chat 能力

| 能力 | Feat AI 组件 | 对应接口 | 备注 |
|---|---|---|---|
| Embedding | `EmbeddingModel` | `/v1/embeddings` | 直接透传 + 计量 |
| 重排 | `RerankerModel` | `/v1/rerank` | 可选 |
| 向量检索 | `VectorStore`（Chroma / Milvus） | — | 语义缓存的 L2，见 [07](07-cache-guard.md) |
| 工具调用 | `McpServer` / `McpClient` | `/mcp` | 见 [07](07-cache-guard.md) |

## 3.7 什么时候用 ChatModel

`ChatModel` 是面向"应用开发者"的高层封装：`chat(messages, tools)` 返回聚合后的 `ChatResponse`，`chatStream(...)` 通过监听器给文本增量。

Ferry 用它做**非流式**调用和**内部调用**（比如内容审核、意图识别），但不用它做流式转发——原因见 §3.4。

---

**相关文档**：[04 流式代理](04-streaming.md) ｜ [07 缓存与内容安全](07-cache-guard.md) ｜ [ADR-0003](adr/0003-streaming-fidelity.md)

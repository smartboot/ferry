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

**不需要改**路由、鉴权、计量、缓存、审计——这就是用 Feat AI 而不是自研适配层的价值。新增厂商的 PR 只碰 `provider/` 包下的一个目录。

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

## 3.7 用 feat-ai 的哪一层

feat-ai 提供三层入口，能力递减、控制力递增：

| 层 | 入口 | 产物 | Ferry 用在哪 |
|---|---|---|---|
| 应用层 | `FeatAI.chatModel(...)` → `ChatModel` | 聚合后的 `ChatResponse` / 文本增量回调 | **内部调用**（审核、意图识别、语义缓存判定） |
| 适配层 | `ChatOptions` + `Provider#createRequest` | 可逐字节消费的 `HttpRest` | **数据面转发**（M1 已实现，§3.8） |
| 传输层 | `Feat.postJson` / `HttpRest` | 裸 HTTP | 不使用，直接用会绕过鉴权与协议适配 |

判断规则：**要"读懂"响应用应用层，要"搬运"响应用适配层。**

数据面属于搬运，不能上到应用层，原因有三个，都可以在代码里核对：

1. **回调只给文本**：`ChatStreamListener` 只有 `onStreamResponse(String)` / `onReasoning(String)` / `onCompletion(ChatResponse)`，
   没有原始 chunk 回调。`OpenAiProvider#parseStreamResponse` 在 `choices` 为空时直接 return，
   而 usage 帧恰恰是 `choices: []` —— 这一帧在解析时被丢掉，`ChatResponse.usage` 因此永远是 `null`。
2. **响应对象装不下元数据**：`ChatResponse` 只有 content / reasoning_content / tool_calls / usage，
   没有 `id` / `object` / `created` / `model` / `finish_reason`，而直连的 OpenAI SDK 会读这些字段。
3. **底层出口被封住**：`ChatModel.options` 是 private 字段且没有 getter，`ChatOptions#getProvider()` 是包级私有。
   拿不到 `HttpRest`，就没法自己接管字节流——一旦选了 `chatModel`，就再也回不到字节透传。

这三条由 `FeatAiBoundaryTest` 钉成断言（同一个 mock 上游、同一份请求，只换 API 层级）。
如果 feat-ai 后续补齐了 `ChatStreamListener#onChunk` 或真正回填 `ChatResponse.usage`，
测试会失败，那时就该重新评估数据面能否上移——见 [09 §9.4](09-roadmap.md)。

反过来说，`spec: anthropic` 之类的协议差异**仍然交给 feat-ai**：Ferry 只在适配层换一个
`Provider` 实现，路由、鉴权、计量、缓存都不用动。这就是选 feat-ai 而不是自研适配层的价值。

## 3.8 M1 的落地方式（已实现）

M1 的转发链路是 **feat-ai 建请求 + 字节透传响应**，两头各取所需：

```java
ChatOptions options = new ChatOptions()
        .baseUrl(provider.baseUrl())        // 写到 /chat/completions 之前那一层
        .apiKey(provider.apiKey())
        .model(candidate.upstreamModel())   // 路由改写后的真实模型名
        .httpOptions(UpstreamIo.tuning(provider))   // 共享 I/O 线程组 + 超时 + 连接上限
        .extraBody(body -> body.putAll(forwardBody)); // 客户端整包参数透传

Provider provider = new OpenAiProvider(options);
HttpRest rest = provider.createRequest(Collections.emptyList(), stream, null);
rest.onResponseHeader(...);     // 2xx 才向客户端提交响应头
rest.onResponseBody(...);       // 逐帧 write + flush
rest.submit();
```

**为什么请求体走 `extraBody` 整包透传**：`Message` 实体只覆盖文本与图片，用它做反序列化会丢掉
`tool_calls`、`tool_call_id`、多模态 content parts。按 §3.5 的原则（宁可透传错，不可静默丢），
M1 让 feat-ai 负责 URL / 鉴权 / `model` / `stream`，其余参数原样写回。

**三条 M1 边界**，都不是遗漏而是取舍：

| 边界 | 原因 | 何时补 |
|---|---|---|
| 只支持 `spec: openai` | 请求体是 OpenAI 结构，直接丢给 Anthropic 的 `/v1/messages` 一定 400 | M2 做消息体映射后再放开 |
| 只开 `/v1/chat/completions` | `Provider#createRequest` 只拼 chat 端点，`completions` / `embeddings` 走它会打错地址 | 按需加独立 builder |
| 连接不复用 | `createRequest` 内部 `Feat.postJson` 每次新建 HttpClient，网关插不进复用点 | 已用共享 `AsynchronousChannelGroup` 挡住线程爆炸；连接复用待 feat-ai 暴露注入点（[09 §9.4](09-roadmap.md)） |

---

**相关文档**：[04 流式代理](04-streaming.md) ｜ [07 缓存与内容安全](07-cache-guard.md) ｜ [ADR-0003](adr/0003-streaming-fidelity.md)

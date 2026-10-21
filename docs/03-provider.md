# 03 · Provider 对接：基于 Feat AI

> [Ferry 文档](README.md) › Provider
>
> 上一篇：[02 服务端](02-server.md) ｜ 下一篇：[04 流式代理](04-streaming.md)

上游协议差异交给 [Feat AI](https://gitee.com/smartboot/feat) 的 `FeatAI.chatModel(...)`：`ChatOptions` 负责连接与参数，`ChatModel` 负责发请求、收响应。Ferry 不拼上游 HTTP，也不解析上游 SSE。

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
        // 解析 Gemini 的流式帧（结果经 ChatModel#chatStream 的 listener 交给网关）
    }

    @Override
    public ChatResponse parseResponse(HttpResponse response) {
        // 非流式响应归一化为 ChatResponse
    }
}
```

**不需要改**路由、鉴权、计量、缓存、审计——这就是用 Feat AI 而不是自研适配层的价值。新增厂商的 PR 只碰 `provider/` 包下的一个目录。

## 3.4 chatStream 的能力边界（M1 已知）

`ChatStreamListener` 只暴露 `onStreamResponse(String)`、`onReasoning(String)`、`onCompletion(ChatResponse)`，
没有原始 chunk 回调。所以 M1 的流式响应是网关**重新组装**的，不是字节透传：

| 字段 | M1 的来源 |
|---|---|
| `id` / `object` / `created` / `model` | 网关生成，整条流内保持不变 |
| `delta.content` / `delta.reasoning_content` | `onStreamResponse` / `onReasoning` 的文本增量 |
| `finish_reason` | 按 `onCompletion` 里有没有 `tool_calls` 推断（`tool_calls` / `stop`） |
| `usage` | **拿不到**：usage 帧是 `choices: []`，`parseStreamResponse` 在这一步直接 return |
| `delta.tool_calls` | 不转发；`onCompletion` 里只有聚合后的结果 |

这不是终态。要恢复到"上游发什么、客户端收什么"，需要 Feat 提供带元数据的 chunk 回调（`onChunk(ChatChunk)`），
见 [09 §9.4](09-roadmap.md)。计量相关的 `usage` 回填放到 M3，不属于本期主链路。

## 3.5 未知字段透传

网关不认识的新参数（`reasoning_effort`、厂商扩展的 `response_format` 等）不能丢：

- 入站：解析时保留原始 JSON，除 `messages` 外的未识别字段落入 `extraBody`（`messages` 走 `Message` 实体，见 §3.8）；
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
| 应用层 | `FeatAI.chatModel(...)` → `ChatModel#chat` / `chatStream` | `ChatResponse` / 文本增量回调 | **数据面全部调用** |
| 适配层 | `ChatOptions` + `Provider#createRequest` | 可逐字节消费的 `HttpRest` | 不使用；只有自研 Provider 时才需要碰 |
| 传输层 | `Feat.postJson` / `HttpRest` | 裸 HTTP | 不使用，直接用会绕过鉴权与协议适配 |

判断规则：**调用模型统一走应用层**。feat-ai 没给、但网关必须回给客户端的字段，
由网关在响应侧补齐，而不是退到适配层自己建请求——后者会让"调用模型"这件事出现两套实现。

`ChatResponse` 的四个语义字段（content / reasoning_content / tool_calls / usage）不够拼出 OpenAI 响应，
缺 `id` / `object` / `created` / `model` / `finish_reason`；流式也拿不到 usage。
这些都由 `ChatProxy` 按规范补，`FeatAiBoundaryTest` 把它们钉成断言：
**Feat 哪天回填了 usage、或给了 `onChunk`，测试会失败，提示可以删掉网关的补字段逻辑。**

协议差异仍然交给 feat-ai：`spec: anthropic` 之类的接入只需要换一个 `Provider`，
路由、鉴权、计量、缓存都不用动。这就是选 feat-ai 而不是自研适配层的价值。

## 3.8 M1 的落地方式（已实现）

M1 的调用链是 **`FeatAI.chatModel` 发请求 + 网关按 OpenAI 结构写回**：

```java
ChatModel model = FeatAI.chatModel(o -> o
        .baseUrl(provider.baseUrl())                 // 写到 /chat/completions 之前那一层
        .apiKey(provider.apiKey())
        .model(candidate.upstreamModel())            // 路由改写后的真实模型名
        .httpOptions(UpstreamIo.tuning(provider))    // 共享 I/O 线程组 + 超时 + 连接上限
        .extraBody(body -> body.putAll(extra)));     // messages 之外的参数原样透传

// 非流式
model.chat(messages, null).thenAccept(resp -> Responder.json(request, 200, completionJson(resp)));

// 流式
model.chatStream(messages, null, listener);          // listener 把文本增量包装成 chunk
```

**消息只搬文本（M1 有意收窄）**：客户端 `messages[].content` 是字符串，或由 `{type:text}` 组成的数组，
会经 `Message.ofSystem/ofUser/ofAssistant` 重建后交给 feat-ai。`tool_calls`、`tool_call_id`、多模态图片
暂不参与——`Message` 实体没有这些字段，硬塞会静默丢掉。这是本期范围，不是"看起来支持其实丢了"，
缺口登记在 [09 §9.4](09-roadmap.md)。

**边界清单**，都不是遗漏而是取舍：

| 边界 | 原因 | 何时补 |
|---|---|---|
| 只支持 `spec: openai` | 请求体由 `Message` 按 OpenAI 结构生成，Anthropic 需要独立的消息体映射 | M2 |
| 只开 `/v1/chat/completions` | `ChatModel` 只拼 chat 端点，`completions` / `embeddings` 走它会打错地址 | 按需加独立调用 |
| 流式没有 `usage` | `parseStreamResponse` 丢弃 `choices: []` 帧 | M3 计量；等 Feat 回填 |
| 断连不取消上游 | `ChatModel` 不暴露 `HttpRest`，没有可取消句柄 | 等 Feat；影响成本不影响正确性 |
| 连接不复用 | `createRequest` 内部 `Feat.postJson` 每次新建 HttpClient | 已用共享 `AsynchronousChannelGroup` 挡住线程爆炸；复用待 feat-ai 暴露注入点（[09 §9.4](09-roadmap.md)） |

---

**相关文档**：[04 流式代理](04-streaming.md) ｜ [07 缓存与内容安全](07-cache-guard.md) ｜ [ADR-0003](adr/0003-streaming-fidelity.md)

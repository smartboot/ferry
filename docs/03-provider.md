# 03 · 服务对接：透明 body 转发

> [Ferry 文档](README.md) › 服务对接
>
> 上一篇：[02 服务端](02-server.md) ｜ 下一篇：[04 流式代理](04-streaming.md)

上游协议同构（客户端与上游都说 OpenAI 协议）的前提下，Ferry 不做实体中转：
请求体克隆后只改写 `model`，其余字段一字不动送上游；上游响应按网络 chunk 原样写回。
上游调用用 feat-core 的 `HttpClient`，URL、鉴权头、连接池、超时由网关自己拼装。
选型过程见 [ADR-0008](adr/0008-transparent-body-forwarding.md)。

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

`base-url` 写到 `/chat/completions` 之前那一层，网关在它后面拼端点。

一个 service 一个池化的 `HttpClient`（连接跨请求复用，`max-concurrency` 即该
service 的连接数上限）；一次候选一个请求：

```java
HttpClient client = clients.computeIfAbsent(service.name(), name -> {
    HttpClient created = new HttpClient(service.baseUrl());
    UpstreamIo.tuning(service).accept(created.options());   // 共享 I/O 线程组 + 超时 + 连接上限
    return created;
});

JSONObject body = (JSONObject) payload.clone();             // 客户端原始请求体
body.put("model", candidate.upstreamModel());               // 唯一被改写的字段

client.post("/chat/completions")
        .header(h -> h.add("Authorization", "Bearer " + apiKey))
        .postJson(body)
        .onResponseBody(this::relayChunk)                    // 逐 chunk 透传（gzip 已解压）
        .submit();
```

## 3.2 协议

当前只放行 `protocol: openai`。同构透传不需要协议实现——OpenAI 形态的对错由上游负责，
网关只搬运。Anthropic / Gemini 等异构协议出现时，该协议的候选走**协议转换层**
（按候选拼消息体、解析响应），与透明转发在同一降级框架下混用，属于 M2+。
在那之前配了别的 protocol 会直接启动失败，不会出现"配了以为生效"。

## 3.3 透明转发的保真边界

透传意味着"上游发什么、客户端收什么"，字段不再经实体中转：

| 字段 | 来源 |
|---|---|
| `id` / `object` / `created` / `model` | 上游原值（此前是网关生成的） |
| `delta.content` / `delta.reasoning_content` | 原样 |
| `delta.tool_calls` 增量 | 原样（此前丢弃，只有聚合结果） |
| `finish_reason` | 原样（此前按有无 tool_calls 推断） |
| `usage` | 原样到达（此前两种模式都拿不到） |
| 未知字段 / 多模态 parts / `logprobs` | 原样 |

网关唯一"合成"的内容：上游流中途断掉时，补一个 `data: {"error":...}` 事件 + `data: [DONE]`
收流——SDK 需要一个能识别的中断信号（见 [04 §4.1](04-streaming.md) 铁律三）。

## 3.4 未知字段透传

网关不认识的新参数（`reasoning_effort`、厂商扩展的 `response_format` 等）不会丢：
请求体整体透传，除了按候选改写的 `model`，网关不区分已知 / 未知字段。
**宁可透传错，不可静默丢**在透传架构下天然成立。

## 3.5 消息范围

不设限：`tool_calls`、`tool_call_id`、多模态 parts 随请求体原样上游。
（此前经 feat-ai `Message` 实体中转时只搬文本，见 ADR-0006 时代的收窄。）

## 3.6 边界清单

| 边界 | 原因 | 何时补 |
|---|---|---|
| 只支持 `protocol: openai` | 透传以协议同构为前提，异构需协议转换层 | M2 |
| 只开 `/v1/chat/completions` | 其他端点同样可透传，但 M1 先只做 chat | 按需放开 |
| 断连取消依赖 `HttpRest#close` | 已接通（`ApiRoute#onClose` -> 取消上游） | — |
| 连接池按 service 名缓存 | M2 热加载换配置需要重建并淘汰旧客户端 | M2 |
| 非流式响应缓冲（≤16MB） | 为了"读完才提交"保住降级窗口 | 可配置化按需做 |
| 内容级治理（改写/审计）需解析响应 | 透传不解析 body；M3 计量按需开旁路解析 | M3 |

## 3.7 非 Chat 能力（M2+）

| 能力 | 说明 | 备注 |
|---|---|---|
| Embedding | `/v1/embeddings` 透明转发 + 计量 | 同构透传直接可用 |
| 向量检索 | 语义缓存的 L2 | 见 [07](07-cache-guard.md) |
| 工具调用 | MCP | 见 [07](07-cache-guard.md) |

---

**相关文档**：[02 服务端](02-server.md) ｜ [04 流式代理](04-streaming.md) ｜ [ADR-0008](adr/0008-transparent-body-forwarding.md)

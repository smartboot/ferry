# 09 · 路线图与风险

> [Ferry 文档](README.md) › 路线图
>
> 上一篇：[08 运行时](08-runtime.md) ｜ 下一篇：[10 待明确问题](10-open-questions.md)

## 9.1 里程碑

| 阶段 | 交付物 | 状态 |
|---|---|---|
| M1 | Feat Cloud 装配 + `ChatModel` 转发 + 模型路由（模型 API / 变体池 / 策略 / 降级）+ SSE 写回 | **已完成** |
| M2 | Anthropic / Gemini 消息体映射、熔断与健康检查、API Key 鉴权、配置热加载 | 待开始 |
| M3 | 配额计量、指标、审计 | 待开始 |
| M4 | 语义缓存、内容安全、控制台 | 待开始 |
| M5 | MCP 托管、插件热加载、分布式配额、多节点 | 待开始 |
| 1.0 | 文档、压测报告、镜像 | 待开始 |

排期原则：**先把数据面做对，再做控制面**。控制面挂了不影响流量，数据面挂了就是事故。

## 9.2 性能基线

Feat demo 在 macOS / 4 核 / JDK 8 / 512MB 堆上的实测（mock 上游，TTFT 1500ms）：

| 场景 | 并发 | 结果 | 网关开销 |
|---|---|---|---|
| 单连接 | 1 | 20/20 | ≈ 11ms |
| 中等 | 20 | 200/200 | ≈ 30ms |
| 高并发 | 1000 | 1000/1000，堆 +1.3MB | 受同机资源竞争影响，不作为成绩 |

Ferry 的目标：非流式附加 P99 < 5ms，流式附加 TTFT P99 < 20ms，4C8G 并发流式 ≥ 3,000。
**所有对外数字必须来自独立压测机的 `ferry-bench` 实测**，不引用竞品、不引用同机数据。

## 9.3 风险登记

| # | 风险 | 影响 | 应对 |
|---|---|---|---|
| R1 | `ChatStreamListener` 只有文本增量，chunk 元数据要网关补 | 高 | M1 已按 OpenAI 结构重组；同时给 feat-ai 提 `onChunk` PR（[ADR-0003](adr/0003-streaming-fidelity.md)） |
| R2 | `feat-cloud-aot` 未授权时每请求 `println` 赞助提示 | 中 | 压测时 stdout 重定向；推动 Feat 改为启动时打印（§9.4 第 2 条） |
| R3 | 无背压 | 中 | 慢客户端可能拖死网关；M2 补"水位 → 断开 + 计数"（[10 Q3](10-open-questions.md)） |
| R4 | chunked 请求体只能同步读 | 低 | OpenAI SDK 默认带 `Content-Length`，可接受 |
| R5 | 单机限流导致多副本配额翻倍 | 中 | M5 用 Redis 原子脚本（[ADR-0004](adr/0004-quota-single-node.md)） |
| R6 | 语义缓存命中率不确定 | 中 | 影子流量评估，< 15% 不默认开启 |
| R7 | Java 8 无虚拟线程 | 低 | AIO 事件驱动 + 独立线程池隔离阻塞点 |
| R8 | 与 Higress 定位重叠导致认知模糊 | 中 | 明确"不做 Ingress"，只谈模型调用治理 |
| R9 | `Provider#createRequest` 每次新建 HttpClient，连接无法跨请求复用 | 中 | 已用共享 `AsynchronousChannelGroup` 挡住线程爆炸；复用待 feat-ai 暴露注入点（§9.4 第 4 条） |

## 9.4 对 Feat 上游的待办

按优先级。这些不是 Ferry 绕过去就算完的事——每一条都是 Feat 作为"AI 网关底座"的真实缺口。

1. **`ChatStreamListener#onChunk(ChatChunk)`** —— 现在只暴露 `onStreamResponse(String)`，
   `id`、`finish_reason`、`tool_calls` 增量在解析完就没有出口了。Ferry 的数据面已经统一走
   `ChatModel#chatStream`，但 chunk 的元数据只能由网关自己补（[03 §3.4](03-provider.md)）。
   Feat 补齐后，`ChatProxy` 里的补字段逻辑可以整段删掉；`FeatAiBoundaryTest` 会先失败，作为提醒。
2. **赞助提示移出每请求路径** —— 目前它污染日志，并在高并发下成为 stdout 串行点。
3. ~~控制器方法支持返回 `RouterHandler`~~ —— **已于 Feat 2.4.3 提供**：`feat-cloud-aot` 直接把工厂方法返回值
   注册成路由处理器，Ferry 的数据面入口因此收敛成一条 `@RequestMapping("/*")`，不再需要逐条 `router.route`。
   继承的约束是"工厂方法无参 + 返回单例"（[02 §2.2](02-server.md)、[ADR-0002](adr/0002-data-plane-router.md)）。
4. **`ChatOptions` 支持注入现成的 `HttpClient`（或复用连接池）** —— 现在 `Provider#createRequest` 内部
   每次都新建客户端，网关只能换掉线程组、换不掉连接复用。要高并发下的 TLS 握手成本可控，
   需要 feat-ai 开放客户端注入点（对应 R9）。
5. **`ChatModel` 提供可取消句柄** —— 网关的断连取消现在只能做到"停止写回"：客户端断开后，
   上游仍会把这次回答生成完、费用照付。`chatStream` 返回的是 `CompletableFuture<ChatResponse>`，
   `cancel()` 止不住 HTTP 请求。最小改动是让 `chatStream` 额外返回一个可 `close()` 的句柄
   （或在 listener 之外暴露请求对象），`ChatProxy#onConnectionClose` 就能真正取消（[04 §4.4](04-streaming.md)）。
6. **`Message` 补齐 OpenAI 的 tool 消息** —— 现在只有 `role` + `content`，
   没有 `tool_calls`、`tool_call_id`、`name`，也没有 `ROLE_TOOL` 常量。M1 因此只搬文本消息
   （[03 §3.6](03-provider.md)）；Feat 要支持 agent 场景，这条迟早要补。
7. **`ChatResponse` 回填 `usage`** —— 流式：usage 帧是 `choices: []`，现在被 `parseStreamResponse`
   直接 return；非流式：`parseResponse` 只取 `choices[0].message`，顶层 `usage` 也没有解析
   （只对比了 AnthropicProvider）。属于 M3 计量，不阻塞主链路。

第 1 条 M1 已用"网关补字段"绕开，代价是 usage 拿不到与 tool_calls 增量不转发；
2 是噪声不是功能；4 是 M2 的性能前置；5 决定成本可控；6、7 是能力补齐。

## 9.5 和同类产品的关系

| 维度 | Ferry | Higress | Kong AI Gateway | LiteLLM |
|---|---|---|---|---|
| 语言 | Java | Go / C++ | Lua / Go | Python |
| 部署 | 单 jar | Envoy + K8s | 网关 + DB | Python 服务 |
| 与 Java 中台集成 | 原生 | 跨语言 | 跨语言 | 跨语言 |
| 定位 | 模型调用治理 | 云原生入口网关 | 通用 API 网关 | LLM 代理 |

差异化不在"功能更多"，而在**同一技术栈、同一交付形态、同一套运维体系**。

---

**相关文档**：[01 总体架构](01-architecture.md) ｜ [ADR 索引](adr/README.md)

# 09 · 路线图与风险

> [Ferry 文档](README.md) › 路线图
>
> 上一篇：[08 运行时](08-runtime.md) ｜ 下一篇：[10 待明确问题](10-open-questions.md)

## 9.1 里程碑

| 阶段 | 交付物 | 状态 |
|---|---|---|
| M1 | Feat Cloud 装配 + 透明 body 转发（初期为 `ChatModel` 转发，见 [ADR-0008](adr/0008-transparent-body-forwarding.md)）+ 模型路由（模型 API / 变体池 / 策略 / 降级）+ SSE 写回 | **已完成** |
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
| R1 | ~~`ChatStreamListener` 只有文本增量，chunk 元数据要网关补~~ | — | 数据面已改透明转发（[ADR-0008](adr/0008-transparent-body-forwarding.md)），不再经 ChatStreamListener；剩余诉求转 §9.4 第 1 条 |
| R2 | `feat-cloud-aot` 未授权时每请求 `println` 赞助提示 | 中 | 压测时 stdout 重定向；推动 Feat 改为启动时打印（§9.4 第 2 条） |
| R3 | 无背压 | 中 | 慢客户端可能拖死网关；M2 补"水位 → 断开 + 计数"（[10 Q3](10-open-questions.md)） |
| R4 | chunked 请求体只能同步读 | 低 | OpenAI SDK 默认带 `Content-Length`，可接受 |
| R5 | 单机限流导致多副本配额翻倍 | 中 | M5 用 Redis 原子脚本（[ADR-0004](adr/0004-quota-single-node.md)） |
| R6 | 语义缓存命中率不确定 | 中 | 影子流量评估，< 15% 不默认开启 |
| R7 | Java 8 无虚拟线程 | 低 | AIO 事件驱动 + 独立线程池隔离阻塞点 |
| R8 | 与 Higress 定位重叠导致认知模糊 | 中 | 明确"不做 Ingress"，只谈模型调用治理 |
| R9 | ~~`Provider#createRequest` 每次新建 HttpClient，连接无法跨请求复用~~ | — | 网关侧已解：按 service 持有池化 `HttpClient`（[ADR-0008](adr/0008-transparent-body-forwarding.md)）；feat-ai 的注入点缺口保留在 §9.4 第 4 条 |

## 9.4 对 Feat 上游的待办

按优先级。**前提说明（[ADR-0008](adr/0008-transparent-body-forwarding.md)）**：数据面已改走
feat-core `HttpClient` 透明转发，不再依赖 feat-ai，下列 feat-ai 的缺口对 Ferry 的主链路
不再构成阻塞——但它们仍是 Feat 作为"AI 网关底座"（面向直接用 SDK 的使用者）的真实缺口，
登记保留，视角从"Ferry 的切身之痛"切换为"Ferry 作为重度 SDK 使用者的需求输入"。

1. **`ChatStreamListener#onChunk(ChatChunk)`** —— 现在只暴露 `onStreamResponse(String)`，
   `id`、`finish_reason`、`tool_calls` 增量在解析完就没有出口了。SDK 使用者要拿完整 chunk
   只能自己补字段。~~Ferry 曾因此整段手搓补字段逻辑~~（已随透明转发删除）。
2. **赞助提示移出每请求路径** —— 目前它污染日志，并在高并发下成为 stdout 串行点。
3. ~~控制器方法支持返回 `RouterHandler`~~ —— **已于 Feat 2.4.3 提供**：`feat-cloud-aot` 直接把工厂方法返回值
   注册成路由处理器，Ferry 的数据面入口因此收敛成一条 `@RequestMapping("/*")`，不再需要逐条 `router.route`。
   继承的约束是"工厂方法无参 + 返回单例"（[02 §2.2](02-server.md)、[ADR-0002](adr/0002-data-plane-router.md)）。
4. **`ChatOptions` 支持注入现成的 `HttpClient`（或复用连接池）** —— `Provider#createRequest` 内部
   每次都新建客户端，SDK 使用者只能换掉线程组、换不掉连接复用，高并发下 TLS 握手成本失控。
   ~~Ferry 曾只能靠共享线程组挡住线程爆炸~~（现已自管连接池）。
5. **`ChatModel` 提供可取消句柄** —— `chatStream` 返回的 `CompletableFuture<ChatResponse>`
   `cancel()` 止不住 HTTP 请求。SDK 使用者的断连取消只能"停止消费"，费用照付。
   ~~Ferry 曾受此限，~~现已直接持有 `HttpRest`、断连即 `close()`（[04 §4.4](04-streaming.md)）。
6. **`Message` 补齐 OpenAI 的 tool 消息** —— 现在只有 `role` + `content`，
   没有 `tool_calls`、`tool_call_id`、`name`，也没有 `ROLE_TOOL` 常量。
   ~~Ferry M1 因此只搬文本消息~~；Feat 要支持 agent 场景，这条迟早要补。
7. **`ChatResponse` 回填 `usage`** —— 流式：usage 帧是 `choices: []`，现在被 `parseStreamResponse`
   直接 return；非流式：`parseResponse` 只取 `choices[0].message`，顶层 `usage` 也没有解析
   （只对比了 AnthropicProvider）。属于计量场景（M3）。

对 Ferry 而言：1–7 已全部不再阻塞主链路；2 是噪声不是功能；4、5 决定 feat-ai 能否服务
高并发网关场景；6、7 是 SDK 的能力补齐。若未来 feat-ai 补齐且异构协议需要 ChatModel
做协议归一（M2+），这些缺口的优先级将重新上升。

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

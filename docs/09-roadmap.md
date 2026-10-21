# 09 · 路线图与风险

> [Ferry 文档](README.md) › 路线图
>
> 上一篇：[08 运行时](08-runtime.md) ｜ 下一篇：[10 待明确问题](10-open-questions.md)

## 9.1 里程碑

| 阶段 | 周期 | 交付物 | 验收 |
|---|---|---|---|
| M0 | 1 周 | 本文档、模块骨架、POM | 评审通过 |
| M1 | 2 周 | Feat Cloud 装配 + OpenAI 单上游 + SSE 保真透传 | 官方 SDK 直连可用，TTFT 开销 < 15ms |
| M2 | 3 周 | Anthropic / Gemini / Ollama + 路由降级 + API Key | 双上游故障自动切换 |
| M3 | 3 周 | 配额计量、指标、审计 | 计量误差 < 2% |
| M4 | 4 周 | 语义缓存、内容安全、控制台 | 缓存命中率可观测 |
| M5 | 4 周 | MCP、插件热加载、分布式配额 | 多节点共享配额 |
| 1.0 | — | 文档、压测报告、镜像 | 可生产试点 |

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
| R1 | `ChatStreamListener` 只有文本增量，流式保真需自建解析 | 高 | M1 走方案 A，同时给 feat-ai 提 `onChunk` PR（[ADR-0003](adr/0003-streaming-fidelity.md)） |
| R2 | `feat-cloud-aot` 未授权时每请求 `println` 赞助提示 | 高 | 压测时 stdout 重定向；推动 Feat 侧改为启动时打印 |
| R3 | 背压缺失（demo 已知限制） | 中 | M1 补写缓冲水位与硬上限（[04 §4.3](04-streaming.md)） |
| R4 | chunked 请求体只能同步读 | 低 | OpenAI SDK 默认带 `Content-Length`，可接受 |
| R5 | 单机限流导致多副本配额翻倍 | 中 | M5 用 Redis 原子脚本（[ADR-0004](adr/0004-quota-single-node.md)） |
| R6 | 语义缓存命中率不确定 | 中 | 影子流量评估，< 15% 不默认开启 |
| R7 | Java 8 无虚拟线程 | 低 | AIO 事件驱动 + 独立线程池隔离阻塞点 |
| R8 | 与 Higress 定位重叠导致认知模糊 | 中 | 明确"不做 Ingress"，只在 README 与官网强调模型调用治理 |
| R9 | feat-ai 的 `Provider#createRequest` 每次新建 HttpClient，连接无法跨请求复用 | 中 | 已用共享 `AsynchronousChannelGroup` 挡住线程爆炸；连接复用待 feat-ai 暴露注入点（§9.4 第 4 条） |

## 9.4 对 Feat 上游的待办

按优先级。这些不是 Ferry 绕过去就算完的事——每一条都是 Feat 作为"AI 网关底座"的真实缺口。

1. **`ChatStreamListener#onChunk(ChatChunk)`** —— 网关保真透传的前提，也是 Feat AI 做"流式客户端"的通用需求。
   现在只暴露 `onStreamResponse(String)`，`finish_reason`、`tool_calls` 增量、`id` 在解析完就没有出口了
   （usage 属计量范畴，见第 5 条，不在此列）。Ferry 因此停在 `Provider` 层（[03 §3.7](03-provider.md)），
   `FeatAiBoundaryTest` 把这一点钉成了断言：Feat 补齐后测试会失败，即提示可以把数据面上移。
2. **赞助提示移出每请求路径** —— 目前它污染日志，并在高并发下成为 stdout 串行点。

~~3. 控制器方法支持返回 `RouterHandler`~~ —— **已于 Feat 2.4.3 提供**：`feat-cloud-aot` 直接把工厂方法返回值
注册成路由处理器，Ferry 的数据面入口因此收敛成一条 `@RequestMapping("/*")`，不再需要逐条 `router.route`。
继承的约束是"工厂方法无参 + 返回单例"（[02 §2.2](02-server.md)、[ADR-0002](adr/0002-data-plane-router.md)）。

4. **`ChatOptions` 支持注入现成的 `HttpClient`（或复用连接池）** —— 现在 `Provider#createRequest` 内部
`Feat.postJson` 每次都新建客户端，网关只能换掉线程组、换不掉连接复用。要高并发下的 TLS 握手成本可控，
需要 feat-ai 开放客户端注入点（对应 R9）。

5. **`ChatModel` 暴露底层请求构造** —— `ChatModel.options` 是 private 且无 getter、
   `ChatOptions#getProvider()` 是包级私有，外部拿不到 `HttpRest`，所以"用 `FeatAI.chatModel` 又保留字节透传"
   目前做不到。一个透传方法就够：

   ```java
   public HttpRest createRequest(List<Message> messages, boolean stream, List<Tool> tools) {
       return options.getProvider().apply(options).createRequest(messages, stream, tools);
   }
   ```

   `ChatResponse.usage` 的重新填充跟着这条一起做收益最大，但它属于 M3 计量，不阻塞 M1。

6. **`Message` 补齐 OpenAI 的 tool 消息** —— 现在只有 `role` + `content`（`TextMessage` / `MediaMessage`），
   没有 `tool_calls`、`tool_call_id`、`name`，也没有 `ROLE_TOOL` 常量。带 function calling 历史的对话
   一旦用 `Message` 反序列化就会静默丢字段，所以 Ferry 只能靠 `extraBody` 整包透传绕过。
   Feat 要支持 agent 场景，这条迟早要补。

1、2 是 M1 的阻塞项；3 已闭环；4 是 M2 的性能前置；5、6 是让上位 API 也能覆盖网关场景的能力补齐。

## 9.5 与同类产品的差异

| 维度 | Ferry | Higress | Kong AI Gateway | LiteLLM |
|---|---|---|---|---|
| 语言 | Java | Go / C++ | Lua / Go | Python |
| 部署 | 单 jar | Envoy + K8s | 网关 + DB | Python 服务 |
| 插件 | Java SPI | Wasm | Lua / Go | Python |
| 与 Java 中台集成 | 原生 | 跨语言 | 跨语言 | 跨语言 |
| 定位 | 模型调用治理 | 云原生入口网关 | 通用 API 网关 | LLM 代理 |

Ferry 的差异化不在"功能更多"，而在**同一技术栈、同一交付形态、同一套运维体系**。
对 Java 团队来说，少一个技术栈，就少一个半夜被叫起来的原因。

---

**相关文档**：[01 总体架构](01-architecture.md) ｜ [ADR 索引](adr/README.md)

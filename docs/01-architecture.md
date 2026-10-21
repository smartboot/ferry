# 01 · 总体架构

> [Ferry 文档](README.md) › 总体架构
>
> 下一篇：[02 服务端：Feat Cloud](02-server.md)

## 1.1 定位

Ferry 是**面向 Java 技术栈的 AI 流量网关**。核心不是"转发 HTTP"，而是"治理 LLM 调用"：

- **协议归一**：对外一个 OpenAI 兼容协议，对内适配多家模型；
- **成本可控**：按 token 计量、配额前置、账单可对；
- **质量可观测**：延迟、错误率、首字节时间、缓存命中率；
- **安全可审计**：谁、在什么时候、调了哪个模型、花了多少 token。

| 属于 Ferry | 不属于 Ferry |
|---|---|
| 模型调用的接入、路由、计量、审计 | 模型推理服务本身 |
| OpenAI 协议兼容与上游适配 | K8s Ingress / 南北向流量网关 |
| 租户 / Key / 配额管理 | 通用规则引擎、业务流程编排 |
| MCP 工具的暴露与聚合 | 物联网设备接入（smart-mqtt 负责） |

一句话：**Higress 管入口，Ferry 管模型调用。**

## 1.2 与 Feat 既有 demo 的关系

Feat 仓库里已经有可运行的参考实现 `demo/feat-ai-gateway`，它验证了数据面的关键约束（见其 `DESIGN.md`）。
**Ferry 是这个 demo 的产品化**，不是另起炉灶：

| | demo/feat-ai-gateway | Ferry |
|---|---|---|
| 定位 | 验证 Feat Cloud 能否扛住 AI 网关数据面 | 可交付的产品 |
| 配置 | 单文件 + 手工改 | 快照 + 热更新 + 控制面 |
| 限流 | 单机滑动窗口 | 单机 → Redis 分布式 |
| 多协议 | OpenAI 为主 | OpenAI / Anthropic / Gemini / Ollama |
| 治理 | 鉴权 + 配额 | + 缓存、内容安全、审计、MCP |
| 交付 | demo | jar / Docker / 信创 |

demo 踩过的坑（数据面要返回 `RouterHandler` 才拿得到 `onClose`、流式必须异步响应、上游共享 I/O 线程组、`include_usage` 要主动注入），Ferry 一律继承，不重复试错。

## 1.3 目标与非目标

### 目标

| 编号 | 目标 | 验收口径 |
|---|---|---|
| G1 | 业务零改造接入 | 只改 `base_url` + `api_key`，SDK 不用动 |
| G2 | 流式不劣化 | 单连接附加 TTFT < 15ms（同机 mock 口径） |
| G3 | 成本可算 | 计量误差 < 2%（与厂商账单对齐） |
| G4 | 单机可跑 | 一个 jar，无强制外部依赖 |
| G5 | 多模型可调度 | 权重 / 成本 / 延迟 / 灰度 / 降级 |
| G6 | 私有化友好 | 全离线部署，适配信创软硬件 |

### 非目标

- 不做多租户 SaaS 计费平台（只做到"可对接"）；
- 不做 Prompt 管理与应用编排；
- 不做模型微调、推理加速；
- 1.0 之前不做 K8s CRD / xDS 控制面；
- 不在网关里做 TLS 终止（交给部署层）。

## 1.4 分层

| 层 | 技术 | 职责 | 详见 |
|---|---|---|---|
| 接入层 | **Feat Cloud**（`FeatCloud.cloudServer` + `Router`） | 进程、路由、Bean、异步响应 | [02](02-server.md) |
| 治理层 | Ferry 自研（`policy` / `metric`） | 鉴权、配额、缓存、内容安全、审计 | [06](06-plugins-quota.md) |
| 适配层 | **Feat AI**（`ChatOptions` + `Provider`） | 协议差异、请求构造、响应解析 | [03](03-provider.md) |
| 控制面 | Feat Cloud 注解路由 | 配置、密钥、报表 API | [08](08-runtime.md) |
| 旁路 | feat-core `HttpClient` | 上游连接、SSE 透传 | [04](04-streaming.md) |

## 1.5 数据流

```
客户端
  │  POST /v1/chat/completions
  ▼
Router（Feat Cloud 装配）
  │  /* 命中 → 返回 RouterHandler → AsyncBodyReadUpgrade（body 异步攒入缓冲）
  ▼
ChatRoute（RouterHandler，数据面入口）        ← 事件线程，不阻塞
  │  鉴权 → 限流 → 缓存 → 内容安全（Filter 链，CompletionStage）
  ▼
ChatProxy
  │  选模型 → 构造 ChatOptions → 选 Provider
  ▼
Feat AI Provider（OpenAI / Anthropic / ...）
  │  submit() → CompletableFuture<HttpResponse>，或 onResponseBody(Stream) 回调
  ▼
逐帧写下游 + flush（写缓冲，不阻塞）
  ├─ 正常结束：解析 usage → 计量 → future.complete(null)
  └─ 连接断开：RouterHandler#onClose → HttpRest.close() → 取消上游
```

全链路只有 `CompletableFuture` 与回调，**不出现 `.get()` / `.join()`**，见 [ADR-0005](adr/0005-async-end-to-end.md)。

## 1.6 技术底座

| 能力 | 用什么 |
|---|---|
| HTTP 服务 / 路由 / Bean | Feat Cloud（`@Controller`、`@RequestMapping`、`@Bean`） |
| 并发模型 | Feat 原生异步：服务端 `CompletableFuture` / `AsyncResponse` / `SSEUpgrade`，客户端 `submit()` / `onSSE`，两端用 `thenAccept` / `whenComplete` 串联（[ADR-0005](adr/0005-async-end-to-end.md)） |
| 数据面长连接入口 | `@RequestMapping("/*")` 返回 `RouterHandler` 单例（保留 `onClose`，断连即取消上游；Feat 2.4.3 起原生支持） |
| 上游调用 | feat-ai `Provider#createRequest()` 建请求（内部 `Feat.postJson`），返回的 `HttpRest` 由 Ferry 挂回调后 `submit()`；响应字节透传 |
| 模型协议抽象 | feat-ai `ChatOptions` + `Provider`（`OpenAiProvider` / `AnthropicProvider`） |
| 模型调用（应用内，不走转发） | feat-ai `FeatAI.chatModel(...)`；数据面**不用**这一层，原因见 [03 §3.7](03-provider.md) |
| 向量 / 嵌入 | feat-ai `EmbeddingModel` / `VectorStore` |
| MCP | feat-ai `McpServer` / `McpClient` |
| 序列化 | fastjson2（与 Feat 一致） |

## 1.7 工程结构：一个模块，按包分层

只有一个 Maven 模块。分层不靠 Maven 模块，靠包路径 + 架构测试。

```
ferry/
├── pom.xml
├── src/main/java/tech/smartboot/ferry/
│   ├── Ferry.java                # 启动入口
│   ├── core/                     # 快照、Exchange、Filter 链、SPI、错误码
│   ├── provider/                 # Feat AI 对接、StreamPublisher
│   ├── server/                   # Feat Cloud 装配、controller、route
│   ├── plugin/                   # 内置插件：auth / quota / cache / guard / mcp
│   └── bench/                    # 压测
├── src/main/resources/feat.yaml  # Feat Cloud 编译期读取
├── src/test/java/                # 含 ArchUnit 包依赖测试
├── conf/ferry.yaml               # 业务配置示例
└── docs/
```

包级依赖规则：

| 包 | 可以依赖 | 禁止依赖 |
|---|---|---|
| `core` | JDK、fastjson2 | feat-cloud、feat-ai、`server`、`plugin` |
| `provider` | `core`、feat-ai | feat-cloud、`server` |
| `server` | `core`、`provider`、feat-cloud | `plugin` 的内部实现（只通过 SPI 调用） |
| `plugin` | `core`、插件 SPI | `server`、feat-cloud |

### 为什么合并成一个模块

- **交付形态一致**：产品承诺"一个 jar 就能跑"，那就只该有一个 jar；
- **版本只有一个**：不用维护 4 个模块的版本对齐；
- **早期边界在变**：M1 阶段 `proxy` / `policy` / `metric` 的归属几乎每周都动，Maven 模块会逼你频繁挪目录、改 POM；
- **构建更快**：单模块编译、打包、IDE 索引都更简单。

### 代价与补偿

| 代价 | 补偿 |
|---|---|
| 失去编译期的模块隔离 | 用 ArchUnit 守住包依赖，CI 里跑 |
| 插件不能独立发版 | 内置插件本来就跟随主版本；第三方插件仍走 `plugins/` 目录 jar 热加载，不受影响 |
| 单测无法只依赖某一个模块 | 测试里按包引入，`core` 依然不碰框架，照样能裸测 |

ArchUnit 规则示例（M1 落地）：

```java
noClasses().that().resideInAPackage("..core..")
    .should().dependOnClassesThat().resideInAnyPackage("..server..", "..plugin..");

noClasses().that().resideInAPackage("..server..")
    .should().dependOnClassesThat().resideInAPackage("..plugin..");
```

> 模块合并只改变"约束放在哪"，不改变"约束本身"。原来靠 Maven 编译失败来保证的事，现在靠测试失败来保证。

## 1.8 请求链路

### 非流式

```
Client → Router → ChatRoute → 鉴权 → 配额预扣 → 缓存 → 内容安全
       → ChatProxy → Provider.createRequest → HttpClient
       → Provider.parseResponse → ChatResponse → 编码 → Client
       → 结算配额 → 审计
```

### 流式

```
Client → Router → ChatRoute → ... → Provider.createRequest(stream=true)
       → HttpClient.onResponseBody(Stream)
       → 逐帧写下游 + flush
       → [DONE] → usage → 结算 → complete(null)
```

流式的四条铁律见 [04 流式代理](04-streaming.md)。

## 1.9 关键决策索引

| 决策 | 结论 | 记录 |
|---|---|---|
| 服务端框架 | Feat Cloud，不裸写 feat-core | 本文 §1.4 |
| 数据面入口 | `/*` 返回 `RouterHandler`，不在控制器里直接处理 | [ADR-0002](adr/0002-data-plane-router.md) |
| 配置模型 | 不可变快照，整份替换 | [ADR-0001](adr/0001-config-snapshot.md) |
| 流式解析 | 自建 `StreamPublisher`，同时推动上游加 `onChunk` | [ADR-0003](adr/0003-streaming-fidelity.md) |
| 限流 | 先单机，Redis 后置 | [ADR-0004](adr/0004-quota-single-node.md) |
| 并发模型 | 全链路异步，禁止阻塞 I/O 线程 | [ADR-0005](adr/0005-async-end-to-end.md) |

---

**相关文档**：[02 服务端](02-server.md) ｜ [03 Provider](03-provider.md) ｜ [09 路线图](09-roadmap.md)

# 当前源码映射与架构差距

> 架构基线：`master`，架构文档提交 `a1a6b413b288e77c80311416c1c3e5325700f167`
>
> **2026-12 增补**：M2 / M3 交付后，本文的历史审计段落（§2–§7）保留为 M1 阶段的记录；当前事实以本节为准：
>
> - **协议**：`protocol/` 包落地——`Protocol`（协议常量）、`Wire`（协议接线表）、`protocol/adapter/`（`MessageConverter` 非流式语义转换 + `StreamRelay` 四方向流式转换）。客户端协议与上游协议任意组合；同协议字节透传，跨协议转换；工具调用/多模态明确 400（§3.5 的"只允许 openai"已过时）。
> - **Provider Driver 边界**：`ProviderConnection` 按 `UpstreamConfig.protocol` 构建端点客户端并携带对应鉴权头（openai：Bearer；anthropic：`x-api-key` + `anthropic-version`）；执行层仍直接依赖 Feat HttpPost，Driver SPI 仍属后续。
> - **治理面**：`metrics/UsageMetrics`（用量/延迟/keyHash 审计，in-process gauge）、`controller/admin/AdminController`（usage/metrics/status/config/logs/reload，鉴权在路由级守卫）。（入口级限流 `RequestLimiter` 曾实现过一版，后为整体简洁移除，需要时再实现。）
> - **路由装配**：管理面与健康端点全部用 Feat Cloud 原生形态——普通值返回方法（usage/status/config→JSONObject、metrics→String 即 text/plain、reload→JSONObject、healthz/readyz→JSONObject；非 200 语义用 `HttpException` 表达：readyz 未就绪 503、reload 失败 400、鉴权失败 401）。鉴权统一在路由级拦截器 `controller/AuthController`（`@InterceptorMapping`：登录会话或 Bearer 双通道、管理台专属面仅会话；方法级 AdminAuthInterceptor 与 console 静态页已移除，React 管理台取代）。`@RequestMapping` 方法**返回 RouterHandler** 只保留给必须头阶段控制的端点：数据面 `/*` 通配（生成代码注册为通配路由）。数据面路由表独立为 `@Bean("routerTable")`：model-apis 配置驱动、volatile 整体替换。Controller 实例不进 Bean 容器（生成代码证据：@Bean 走 `addBean`，@Controller 不走），所以两个 Controller 互不引用、只依赖 @Bean。
> - **热更新**：`ProviderRegistry.reload`（新一代连接构建→原子替换→旧代 retire；在途请求按 `ProviderConnection` 引用计数排干后关闭）+ `RouterTable.applyConfig`（volatile 路由表重建）。`AdminController.reloadNow` 编排：先换连接池、再换路由表；管理面视图与鉴权从 `ProviderRegistry.config()` 读当前快照（换代后立即新鲜）。
> - **转发层收口**：`Forwarder.recordCompletion` 是每请求唯一终态出口（指标 + 访问日志 + 准入租约释放 + 连接引用释放）；`ForwardContext` 的 acquire/release 归属权经过 synchronized 串行，热更新换代不会切断在途流。
> - **测试**：40+ 项，新增 `EdgeCaseForwardingTest`、`OpenAiEndpointsTest`、`AdminEndpointsTest`、`RateLimitTest`、`ReloadTest`、`UsageMetricsTest`、`MessageConverterTest`、`StreamRelayTest`、`AnthropicProtocolTest`，以及真容器冒烟 `ContainerBootstrapTest`（`FeatCloud.cloudServer` 完整启动，验证注解装配链路）。集成测试用共享装配器 `GatewayTestHarness` 镜像注解装配语义。
>
> 当前实现复核：`master`，SSE 断连与截断检测提交 `8724b9b7ef3597654a76eddae1a6f286d317a6a1`。Java 8 Maven CI 24 项测试通过，Docker 构建及容器启动检查通过；已验证客户端断连取消上游 SSE，以及上游缺少 `[DONE]` 时向客户端发送异常终态。
>
> **2026-12-06 包结构重排**：`core/` 解散——`core/config` → `config/`、`core/route` → `route/`（`ModelRouter` 更名 `RoutePlanner`，与 feat `Router`、`RouterTable` 彻底区分）；`controller/forward/` 提升为顶层 `forward/`（转发执行引擎不嵌在入口层下）；`Responder` 移入 `protocol/`、`KeyHasher` 移入 `metrics/`。`controller/` 现只含 HTTP 入口（`GatewayController`、`ModelApiHandler`、`admin/`）与路由装配 `RouterTable`。§2–§7 历史段落中的旧类名/包名按此对照。
>
> **2026-12-19 包结构重排（对齐阿里巴巴 Java 规范的 Web 层收口）**：类名、Bean 名、mapper 接口名与行为全部不变，仅移动包位置——`api/` 5 个管理台 CRUD 控制器 → `controller/api/`（`GatewayInstanceController` 挂 `/admin` 前缀，归 `controller/admin/`）；`security/AccessController`（登录/会话守卫/网关中继拦截器）→ `controller/`；`controller/DbConfigReloader`、`instance/GatewayProber` → 新建 `admin/`（管理面运行时 Bean，非 Controller）；`metrics/KeyHasher`、`persistence/config/Crypto` → `security/`（凭证加密/哈希工具）；`persistence/config/ConfigBridge` → `persistence/`。`api/`、`instance/`、`persistence/config/` 目录删除。包私有耦合对（`RouterTable`↔`ModelApiHandler`、`ConfigLoader`↔`FerryConfig.populate`、`ProviderRegistry`↔`ProviderConnection`、`Forwarder`↔`ForwardContext`）同包不动；`route/` 保持纯内存零网络依赖。所有 @Bean 显式名与 mapper 包路径（`mybatis-config.xml`）不变，`mvn clean package` 后真实进程冒烟全过。
>
> **2026-12-19 类名直观化 + 实体 DO 后缀（同日两轮）**：① 三个"看名猜职责"的类更名——`AccessController`→`AuthController`（管理面门卫：登录会话+鉴权拦截器）、`GatewayController`→`DataPlaneController`（数据面通配入口+healthz/readyz，消除与 GatewayInstanceController 的 Gateway 撞名）、`ServiceConfig`→`UpstreamConfig`（上游连接配置，避开 Service 惯性语义；YAML 键 `services:` 与 DB 契约不变）。② 10 个实体统一 `XxxDO` 后缀（`ApiKeyDO`…`RouteStrategyEntity`→`RouteStrategyDO` 归一）。Controller 非 Bean、@Bean 名全显式，均无注入风险；§2–§7 历史段落旧名按此对照。
>
> **2026-12-19 晚间补充：Web 层三平面对称 + 鉴权语义调整**：`controller` 按平面三分——`controller/dataplane/`（DataPlaneController + RouterTable/ModelApiHandler 包私有耦合对）、`controller/api/`（五类资源 CRUD + MetricsController + `ApiInterceptor`：Authorization 优先、未传回落会话、guard 先于网关转发声明）、`controller/admin/`（`AdminInterceptor`：/admin 全部仅登录会话）；`controller/` 根只留跨平面的 `AuthController`（login/logout）；共享密钥比对口径在 `security/AdminAuth`。GatewayProber 探活改远程 `POST /login` 换 FEAT_SESSION 再访问（Bearer 不再被 /admin 接受）；metrics 端点迁 `/api/v1/metrics`（Prometheus Bearer 抓取）；`openapi.json` 自述文档与其端点移除。
>
> **2026-12-20 上游 provider 查询收口进 `service/` 包**：新建 `tech.smartboot.ferry.service` 包，提供 `@Bean("upstreamService")` 的 `UpstreamService`——按 provider 名称解析当前生效的上游连接与配置（`client(provider)` / `config(provider)` / `isReady()`），封装对 `UpstreamClientManager` 的查表。消息转发状态机留在 `DataPlaneController`（路由策略/候选顺序在本类：权重主选、降级重试、流式 `StreamRelay` 与缓冲中继、跨协议接线、响应头/体回写、终态记账 `RequestOutcome`、in-flight 取消），仅将就绪检查与候选连接获取改为经 `upstreamService`；`ForwardContext` 已从 `controller/dataplane/` 移除（不再被引用）。`@Bean` 名显式为 `upstreamService`，AOT 生成的 `UpstreamServiceCloudService` 按字段名注入 `upstreamClientManager`，Controller 按字段名注入 `upstreamService`；`mvn clean package` 通过。
>
> 本文区分已落地代码与尚未完成/验证的事项。源码变更前仍应重新确认目标分支 HEAD。

## 1. 总体结论

当前仓库是一个单 Maven 模块、单 JVM 的最小数据面实现。最近一轮补齐了 Provider 启动注册、Chat Completions 上游地址、非流式/SSE 响应回写、候选重试、终态收尾、SSE `[DONE]` 截断检测和独立 RoutePlanner。GitHub Actions 已在 Java 8 环境完成 Feat 2.4.3-SNAPSHOT 安装、Ferry test/package；24 项测试全部通过，其中真实 HTTP 集成测试覆盖 JSON 透传、fallback 和 SSE usage/[DONE]。这证明当前最小链路具备可重复构建和基本集成验证，但尚不代表生产级稳定性或所有异常分支已经验收。下一步继续补齐异常场景，再扩展 Provider Driver 能力。

现有代码与目标架构的主要偏差：

1. `ModelApiHandler` 仍承担 API 认证、端点检查、请求体读取和 JSON 解析；协议层与通用入口边界仍可继续收敛。
2. `ProviderRegistry.init()` 已按 `FerryConfig.services()` 创建连接，并通过 `providerRegistry` 注入执行层。
3. `Forwarder` 已实现响应头/响应体回写、非流式有界缓冲、SSE chunk 透传、候选切换和错误终态；本轮补齐请求构造/提交异常兜底、活动请求注册与客户端取消的同步边界，以及终态 future 完成保证。
4. Provider 缺失、候选耗尽和执行失败已有 502 终态响应与 future 收尾。
5. Provider 客户端、共享 I/O 线程组已纳入 Registry 生命周期，并通过 Feat `@PreDestroy` 释放；仍需在实际 Cloud 运行时验证销毁回调。
6. 插件 API 尚不存在；现在不应直接将 Controller、Config 或 HttpClient 包装为插件接口。
7. README 的 Feat AI ChatModel 说明与当前实际 Feat Core HttpClient 代码不一致。

## 2. 类级映射

处置术语：
- **保留**：职责正确，可能补充测试或小幅调整。
- **拆分**：当前类混合多个稳定职责。
- **迁移**：职责正确但 package 位置不符合目标边界。
- **合并/删除**：存在重复模型或无实际用途；须在确认引用后执行。
- **暂缓**：M1 不需要，不为未来需求提前实现。

| 当前类 | 当前职责/事实 | 目标归属 | 建议处置 |
|---|---|---|---|
| `Ferry` | Feat Cloud 启动入口 | `bootstrap` | 保留；补齐优雅关闭与资源生命周期装配 |
| `GatewayController` | 创建 Feat Router、注册入口路径、分发连接关闭事件 | `api` 接入装配 | 保留并精简；避免承载协议业务逻辑 |
| `ModelApiHandler` | 认证、端点分发、读 body、JSON 解析；委托 RoutePlanner 解析模型与候选计划 | `api/openai` | 已完成第一轮职责拆分；后续可将协议端点处理与通用入口进一步分离 |
| `Responder` | OpenAI 风格 JSON 错误和基础响应输出 | `api/openai` | 保留并限定为协议响应工具；完善状态码、头和响应已提交状态约束 |
| `ForwardContext` | 单请求状态：HttpRequest、请求体、future、活动 HttpRest、generation 和响应状态 | `gateway/execution` | 仅在转发包内部使用，不持有 Feat Router Context |
| `Forwarder` | 按有序 `List<RouteStrategy>` 调用 Provider、回写响应、处理重试与取消 | `gateway/execution` | 直接消费 RoutePlanner 的不可变候选列表；暂不增加 Driver 抽象 |
| `ConfigException` | 配置异常 | `config` | 保留 |
| `ConfigLoader` | YAML 解析、字段/引用校验、创建快照 | `config` | 保留；继续保持无网络副作用、可单测 |
| `FerryConfig` | Feat Bean 装配配置并暴露不可变快照 | `config/bootstrap` | 保留；明确配置装配与纯配置模型的边界 |
| `ServiceConfig` | Provider 连接配置：URL、凭证、超时、并发 | `provider/config` | 保留并考虑重命名为 `ProviderConfig`；避免 Service 与 Feat Service 概念混淆 |
| `ModelApiConfig` | 客户端入口、协议、basePath、apiKeys、模型及 fallback | `api/config` 或 `gateway/model` | 拆分配置语义；入口配置与模型目录不应长期混成一个类 |
| `ModelConfig` | 公开模型名和变体列表 | `gateway/model` | 保留，语义可收敛为 ModelDefinition |
| `RouteStrategy` | Provider 标识、上游模型名、权重 | `gateway/routing` | 作为配置项和运行时候选共用的数据类型；Forwarder 不使用权重字段 |
| `RoutePlanner` | 将公开模型名、权重变体和显式 fallback 解析为不可变 `List<RouteStrategy>` | `gateway/routing` | 已从 ModelApiHandler 抽离；保持纯配置决策，不访问网络和 Provider Runtime |
| `RouteCandidate` / `RoutePlan` | 曾用于包装运行时目标和候选列表 | `gateway/routing` | 已删除；当前直接使用 `RouteStrategy` 列表，避免重复模型 |
| `FallbackConfig` | 显式 fallback Provider 与模型 | `gateway/routing` 配置 | 保留为配置声明；与候选计划的去重和顺序规则统一 |
| `ProviderConnection` | 每 Provider 一个 Feat Core HttpClient，URL 指向 `/chat/completions`，使用 Registry 注入的共享 I/O 线程组；提供 close | `provider/runtime` | 保留概念；将 Driver 与连接池生命周期分开 |
| `ProviderRegistry` | 启动时创建共享 I/O 线程组及 Provider 连接；`@PreDestroy` 关闭客户端、线程组 | `provider/runtime` | 已完成第一版资源生命周期；仍需验证 Cloud 销毁回调及在途请求退出顺序 |
| `ConfigLoaderTest` | YAML 解析和校验测试 | 测试 | 保留并扩充配置边界用例 |
| `ModelRouterTest` | 模型路由候选、fallback 去重和不可变列表测试 | 测试 | 已随 RoutePlanner 独立测试 |
| `MockUpstream` | Mock HTTP 上游，返回 JSON/SSE | 测试 | 已接入 GatewayForwardingTest；`lastBody` 与 SSE 断连观测状态均为实例级 |
 
## 3. 关键问题与证据

### 3.1 Provider 实例装配已补第一版

`ProviderRegistry` 通过 `@Autowired` 注入 `FerryConfig`，在 `@PostConstruct init()` 中创建共享 `AsynchronousChannelGroup`，遍历 `config.services()` 并创建 `ProviderConnection`；初始化失败会关闭已创建客户端及线程资源并使启动失败。`ProviderConnection` 将配置中的 base-url 与 `/chat/completions` 拼接后创建 Feat Core HttpClient。Registry 的 `@PreDestroy` 会关闭所有 HttpClient，再关闭共享通道组和执行器。新增 `ProviderRegistryTest` 覆盖配置 Provider 注册和未知名称查询。

**已验证**：Java 8 CI 中 ProviderRegistryTest 通过。**尚待验证**：真实 Feat Cloud 运行时的销毁回调，以及关闭时在途请求的退出策略。

### 3.2 Forwarder 已有第一版执行闭环，尚未端到端验收

`Forwarder` 当前通过 Feat Core HttpPost 发起上游请求，直接消费 RoutePlanner 返回的不可变候选列表；每个请求维护独立 generation，旧候选回调会被丢弃。非流式响应使用 16 MiB 上限的缓冲后回写；SSE 响应按收到的原始 chunk 回写并 flush；只额外检测 OpenAI Chat Completions 的 `data: [DONE]` 终止行，不解析或改写业务事件。只有 408、429 和 5xx 状态会触发状态码重试；网络/响应中断可在响应尚未开始时切换候选。SSE 已经写出数据后不再切换 Provider；若上游结束时没有 `[DONE]`，向客户端追加明确的 SSE 错误终态，而不是把截断流伪装成正常完成。响应头延迟到候选确认后、首个 SSE chunk 或非流式响应结束时再写入，避免重试候选遗留响应头；同时过滤 Connection 声明的 hop-by-hop 字段、保留 Content-Encoding，并支持多值响应头。候选耗尽、Provider 缺失和失败路径会返回 502 并完成 future；客户端断连会关闭当前 HttpRest。

**已验证**：Java 8 CI 的 `GatewayForwardingTest` 通过，覆盖真实 HTTP 非流式转发、模型名改写、扩展字段透传、主 Provider 500 后 fallback，以及 SSE usage 帧和 `[DONE]`。整个测试集 24 项通过，0 failures / 0 errors / 0 skipped。**本轮补充**：同步请求构造/提交异常进入统一失败收尾；上游 HttpRest 只有在请求仍处于活动 generation 时才能挂入上下文，客户端断连与挂载操作通过上下文同步；重试时主动关闭上一候选；响应关闭异常不会阻止 future 完成；流式中断错误帧会 flush。新增 6 路并发请求集成覆盖，并将 MockUpstream 请求体状态改为实例级；`finish()` 现在会关闭当前上游 HttpRest。新增真实 TCP 集成测试：客户端收到首个 SSE 事件后主动断连，Mock 上游确认 Ferry 关闭了对应的上游流；另一个集成场景验证上游只发出部分事件便关闭时，客户端收到明确的异常终态且不会收到 `[DONE]`。**仍需补充**：零长度响应、chunked/gzip、非 2xx 错误体、408/429，以及 Provider Registry 关闭时在途请求退出。

**Feat 依赖修复**：本轮还确认 Feat Core 的 `HttpRestImpl.submit()` 原先在提交请求体异常时只打印堆栈，未完成 future，导致 Ferry 的 `onFailure` 无法执行。该问题已在 Feat 合并修复（`5b61e1390cd5c967562a850818e23c382e720bbf`），Ferry CI 已将 Feat snapshot 固定到该提交。这样提交阶段异常会以 exceptional completion 进入 Forwarder 的失败/降级路径。

### 3.3 API Handler 与路由决策已完成第一轮拆分

`RoutePlanner` 独立负责公开模型名匹配、权重主选、其余变体排序、fallback 展开与去重，并返回不可变 `List<RouteStrategy>`。`ModelApiHandler` 只负责 HTTP 入口、鉴权、端点分发、请求体读取和协议 JSON 解析；`Forwarder` 直接消费该列表。

**后续方向**：若新增第二种客户端入口，再把协议无关的 GatewayRequest 与通用入口编排抽离；当前不提前引入通用 Filter 链或第三方 Router SPI。

### 3.4 候选配置与运行时结果重复

`RouteStrategy` 同时作为配置项和运行时候选，包含 Provider、上游模型和权重。此前额外引入的 `RoutePlan` 与 `RouteCandidate` 没有提供足够独立的业务语义，现已删除；`RoutePlanner` 负责归一化模型名并返回不可变列表，`Forwarder` 不使用权重字段。

**当前约束**：路由算法保持在 RoutePlanner 内；只有出现第二种实际运行时表示或明确扩展需求时，才考虑引入独立候选模型，不为类型隔离而增加包装类。

### 3.5 Provider Driver 尚未形成独立边界

当前 `ServiceConfig.protocol` 只允许 `openai`。`ProviderConnection` 已负责将 base-url 组合为 Chat Completions endpoint 并添加 Bearer 凭证；`Forwarder` 仍直接依赖 `ProviderConnection` 和 Feat HttpPost，协议适配与执行状态机尚未解耦。

**整改方向**：Provider Runtime 管连接池和资源；内置 OpenAI-compatible Driver 负责 endpoint、认证头和上游协议细节；Execution 只依赖 Ferry 定义的 Provider 调用契约。Driver 使用 Runtime 提供的共享 HTTP 资源，不自行创建连接池。先把内置 Driver 边界稳定，再开放 SPI。

### 3.6 资源生命周期仍未完全闭合

`ProviderConnection.close()` 关闭各自的 HttpClient；`ProviderRegistry` 创建并持有共享 `AsynchronousChannelGroup` 和 ExecutorService，关闭时先关闭所有 Provider Client，再调用 `shutdownNow()` 关闭通道组与执行器，并通过 Feat Cloud 的 `@PreDestroy` 接入 Bean 销毁流程。不能让单个 ProviderConnection 私自关闭共享线程组。

**尚待验证**：需要在真实 Feat Cloud 关闭流程中验证 `@PreDestroy` 确实执行，并明确关闭时如何等待或取消在途请求。

### 3.7 Java 运行版本声明仍需实测

此前 `Forwarder` 对 `List` 调用 `removeFirst()` 的 Java 8 兼容问题已随执行层重写消除；RoutePlanner 使用 `ArrayList` 整理候选，Forwarder 使用索引遍历不可变列表。`pom.xml` 仍声明 source/target 1.8，但这并不能单独证明运行时兼容性。

**整改方向**：继续以 Java 8 为暂定基线，执行实际 JDK 8 编译与运行测试；未验证前不要扩大 README 的兼容承诺。

### 3.8 配置语义需统一

`ModelApiConfig` 同时保存入口协议、路径、消费者 API Key 和模型目录；`ServiceConfig` 实际表达 Provider。配置字段 `protocol` 当前既被用作 Provider 协议选择，又没有插件 Driver Registry 的实际绑定。

**整改方向**：保留 YAML 的简洁性，但在内部对象中明确 Client API Protocol、Provider Driver ID、Provider 实例和 Model Definition 的不同语义。不要为了概念拆分而增加无意义的多层配置文件。

## 4. README 与交付说明

README 已完成第一轮校准，当前说明与已验证 M1 能力保持一致：

- 上游调用明确为 Feat Core HttpClient，不再声称 Ferry 使用 Feat AI ChatModel 作为透明代理必经层。
- 架构图和代码目录使用真实的 `controller`、`forward`、`route`、`config`、`protocol`、`provider`、`metrics` package。
- 明确当前仅支持 OpenAI-compatible 上游，completions / embeddings 端点暂返回 501。
- 明确 M1 已支持入口级 API Key 白名单、JSON/SSE 转发、模型权重选择和有限 fallback。
- 移除不存在的 `X-Ferry-Route`、`first-token-timeout` 和 `--config` 命令行参数示例。
- 构建说明改为先安装 CI 固定的 Feat 2.4.3-SNAPSHOT，再执行 `mvn clean test package`；运行时配置覆盖使用 `ferry.config` 系统属性或 `FERRY_CONFIG` 环境变量。

后续只在功能和测试发生变化时同步 README，避免文档领先于实现。

## 5. 后续交付改进

M1 已补充 `/healthz` 与 `/readyz`、Provider Registry 就绪状态、8 MiB 请求体上限及 HTTP 413、JSON Content-Type 校验、模型列表 JSON 转义、容器运行文件，并对默认示例入口启用演示消费者 Key。路由校验要求每个模型至少有一个正权重 Provider，零权重 Provider 只作为前序候选失败后的备选。Java 8 CI 24 项测试全部通过；Docker 镜像构建与容器健康检查也已通过。新增的 SSE 客户端断连测试包含在该 24 项测试中。

## 6. 推荐整改顺序

### 阶段 A：最小数据面端到端验收
1. 已有 `ProviderRegistryTest` 验证 Provider 注册，`ModelRouterTest` 验证 fallback 去重、默认模型名和不可变候选列表。
2. 已新增 `GatewayForwardingTest` 并接入 `MockUpstream`，覆盖 JSON 转发、模型改写、扩展字段透传、主 Provider 500 后 fallback，以及 SSE usage 帧与 `[DONE]`。
3. 已覆盖真实客户端 SSE 断连并验证上游流取消，也已覆盖上游首包后中断并返回异常终态；尚需覆盖 408/429、chunked/gzip、Provider 缺失、候选耗尽和 Registry 关闭时在途请求退出。
4. GitHub Actions Maven CI 已通过：固定 Feat 2.4.3-SNAPSHOT 源码提交 `5b61e1390cd5c967562a850818e23c382e720bbf`，先安装 Feat，再在 Java 8 上执行 Ferry test/package；24 项测试全部通过。
5. 已将同步异常、关闭异常纳入统一收尾，并保持 finished 原子门闩；真实客户端 SSE 断连已验证上游流被取消，上游缺少 `[DONE]` 也已验证会返回异常终态。仍需针对超时和 Registry 关闭增加端到端测试，验证请求/连接无泄漏。

### 阶段 B：核心模型与职责收敛
1. 当前执行层直接消费 RoutePlanner 返回的不可变 RouteStrategy 列表，不再维护重复的候选包装类型。
2. 已删除仓库内无引用的旧 Candidate 类。
3. 已将模型匹配、权重选择、fallback 展开从 ModelApiHandler 移入 RoutePlanner，并增加独立单测。
4. 下一步只需评估 ProviderConfig、ModelDefinition 的命名和配置边界，不做无必要的全量类迁移。

### 阶段 C：Provider Driver 与资源生命周期
1. 明确 Driver 与 Feat HttpClient 的关系，Execution 不直接依赖 Feat HttpPost。
2. 统一连接池、共享 I/O 线程组和关闭生命周期。
3. 对配置引用缺失、创建失败和关闭异常增加测试。
4. 核心契约稳定后再实现 Provider Driver SPI。

### 阶段 D：插件契约与文档校准
1. 在核心接口稳定后确定 Provider Driver SPI。
2. API Protocol SPI 只在确有第二种客户端入口需求时实现。
3. Router、Policy、Observability 保持内置，暂不做外部 SPI。
4. 明确插件元数据和版本校验；首版只加载管理员信任的插件。
5. 更新 README、配置示例与架构文档，使描述与代码一致。

## 7. 本阶段明确不做

- 不立即创建完整 Plugin Manager、插件市场或热插拔机制。
- 不引入 Redis、数据库、消息队列、配置中心或微服务。
- 不为了目录对齐而一次性搬迁全部类。
- 不在转发闭环未验收前宣称 M1 主链路完成。
- 不在未确定 JDK 基线前调整所有集合实现。

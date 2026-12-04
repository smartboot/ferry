# 当前源码映射与架构差距

> 审计基线：`master`，架构文档提交 `a1a6b413b288e77c80311416c1c3e5325700f167`
>
> 本文只记录源码事实与整改建议，不代表已经修改代码。源码变更前应重新确认目标分支 HEAD。

## 1. 总体结论

当前仓库是一个单 Maven 模块、单 JVM 的早期数据面实现。配置解析、模型入口、权重候选生成、Provider HTTP Client 和客户端断连回调已有初步代码；但核心转发链路仍未闭合。当前最重要的工作不是增加插件类型，而是厘清请求决策、Provider 运行时和执行状态机的边界，并让一条 OpenAI Chat Completions 请求可靠完成。

现有代码与目标架构的主要偏差：

1. `ModelApiHandler` 集中了 API 入口、认证、端点检查、请求体读取、模型解析和候选决策。
2. `ProviderRegistry.init()` 为空，当前源码没有连接实例注册路径；`connection(name)` 只查 Map。
3. `Forwarder` 的响应头和响应体回调仍为空，无法形成可用的客户端响应闭环。
4. Provider 缺失或候选耗尽时，部分路径没有错误响应及 future 完成。
5. Provider 连接池和共享 I/O 线程组没有完整关闭编排。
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
| `ModelApiHandler` | 认证、端点分发、读 body、JSON 解析、模型匹配、权重随机和 fallback | API + Gateway | 拆分；入口协议处理留在 API，模型解析与候选计划移入 Gateway |
| `Responder` | OpenAI 风格 JSON 错误和基础响应输出 | `api/openai` | 保留并限定为协议响应工具；完善状态码、头和响应已提交状态约束 |
| `ForwardContext` | 单请求可变状态、上游句柄、候选与 future | `gateway/execution` | 保留概念并重构；不暴露 Feat Router Context 作为长期公共契约 |
| `Forwarder` | 上游请求、候选尝试、取消；响应回调目前为空 | `gateway/execution` | 重构为核心执行器；核心掌握状态机，Driver 负责上游适配 |
| `ConfigException` | 配置异常 | `config` | 保留 |
| `ConfigLoader` | YAML 解析、字段/引用校验、创建快照 | `config` | 保留；继续保持无网络副作用、可单测 |
| `FerryConfig` | Feat Bean 装配配置并暴露不可变快照 | `config/bootstrap` | 保留；明确配置装配与纯配置模型的边界 |
| `ServiceConfig` | Provider 连接配置：URL、凭证、超时、并发 | `provider/config` | 保留并考虑重命名为 `ProviderConfig`；避免 Service 与 Feat Service 概念混淆 |
| `ModelApiConfig` | 客户端入口、协议、basePath、apiKeys、模型及 fallback | `api/config` 或 `gateway/model` | 拆分配置语义；入口配置与模型目录不应长期混成一个类 |
| `ModelConfig` | 公开模型名和变体列表 | `gateway/model` | 保留，语义可收敛为 ModelDefinition |
| `RouteStrategy` | Provider 标识、上游模型名、权重 | `gateway/routing` | 作为配置声明保留或改名；不要同时充当运行时决策对象 |
| `FallbackConfig` | 显式 fallback Provider 与模型 | `gateway/routing` 配置 | 保留为配置声明；与候选计划的去重和顺序规则统一 |
| `Candidate` | 持有 ServiceConfig、上游模型名、权重 | `gateway/routing` | 当前仓库内未发现引用；确认无外部/生成代码依赖后删除，避免与 RouteStrategy 双轨 |
| `ProviderConnection` | 每 Provider 一个 Feat Core HttpClient，持有共享 I/O 线程组 | `provider/runtime` | 保留概念；将 Driver 与连接池生命周期分开，补充 close 与共享线程组关闭 |
| `ProviderRegistry` | 名称到 ProviderConnection 的 Map；init 为空 | `provider/runtime` | 重构；启动阶段依据配置创建并注册连接，校验缺失项，统一关闭 |
| `ConfigLoaderTest` | YAML 解析和校验测试 | 测试 | 保留并扩充配置边界用例 |
| `MockUpstream` | Mock HTTP 上游，返回 JSON/SSE | 测试 | 保留并改为可并行隔离的测试 fixture，避免静态共享状态 |
 
## 3. 关键问题与证据

### 3.1 Provider 实例没有装配闭环

`ProviderRegistry` 的 `@PostConstruct init()` 当前为空；`connection(provider)` 仅执行 `connections.get(provider)`。在仓库当前源码中没有找到其他填充该 Map 的调用点。与此同时 `Forwarder` 依赖该查询结果发起请求。

**整改方向**：Provider Registry 在启动装配阶段根据不可变 Provider 配置创建连接实例；若某个 Provider 创建失败，应阻止引用它的模型配置对外服务，并确保已创建资源回滚关闭。连接池不得由每个请求创建。

### 3.2 Forwarder 尚不是可工作的转发状态机

`Forwarder` 的 `onResponseHeader` 和 `onResponseBody` 回调为空。Provider 不存在且候选列表耗尽时，代码中的错误响应逻辑被注释；候选链耗尽后没有完整的终态处理。当前响应状态码判断表达式也需要重新明确 2xx、可重试非 2xx 和不可重试错误的规则，避免没有候选时将错误响应误当成功路径。

此外，`forward()` 对传入候选列表执行 `removeFirst()`，会修改调用方传入的列表；而 `ModelApiHandler.decide()` 的注释声称返回不可变列表，与实际返回的 LinkedList 不一致。执行层应接收不可变 RoutePlan，并在自己的请求状态中维护候选索引/队列副本。

### 3.3 API Handler 与路由决策耦合

`ModelApiHandler` 同时处理 HTTP 头阶段校验、API Key、路径端点、请求体读取、JSON 解析、公开模型名解析、权重选择及 fallback 展开。这使协议接入和路由算法无法独立测试，也不利于后续增加 Anthropic 入口。

**整改方向**：API 层产出经过协议解析的 GatewayRequest；Gateway Model Resolver 解析公开模型；Router 生成 RoutePlan。M1 不需要通用 Filter 链或第三方 Router SPI。

### 3.4 候选配置与运行时结果重复

`RouteStrategy` 和 `Candidate` 都携带 Provider/上游模型/权重。仓库当前源码中未发现 `Candidate` 的引用；`Forwarder` 实际消费的是 `RouteStrategy`。

**整改方向**：配置声明与运行时决策只保留各自必要的数据模型。建议配置层保留 Provider 引用、上游模型名、权重；路由计算产出不可变 RouteCandidate（Provider 标识、上游模型名及必要路由元数据）。删除未使用的旧类前再次全仓检索引用。

### 3.5 Provider Driver 尚未形成独立边界

当前 `ServiceConfig.protocol` 只允许 `openai`，`ProviderConnection` 直接创建 HttpClient，`Forwarder` 自己拼接 `/chat/completions` 和 Authorization 头。连接池资源、上游协议适配与核心执行逻辑因此耦合。

**整改方向**：Provider Runtime 管连接池和资源；内置 OpenAI-compatible Driver 负责上游 URL、认证头和请求协议细节；Execution 只依赖 Ferry 定义的 Provider 调用契约。Driver 使用由 Runtime 提供的共享 HTTP 资源，不自行创建连接池。

### 3.6 资源生命周期不完整

`ProviderConnection` 使用静态共享 `AsynchronousChannelGroup`，但当前类没有关闭 HttpClient 或共享线程组的生命周期入口。多个 Provider 共享 GROUP，不能简单地在关闭一个 Provider 时关闭整个线程组。

**整改方向**：由 Provider Runtime/资源管理器统一创建和关闭所有 Provider Client；所有在途请求停止或取消后，再关闭各 Client，最后关闭共享 I/O 线程组。不要让单个 ProviderConnection 私自关闭共享资源。

### 3.7 Java 运行版本声明存在风险

`pom.xml` 的 source/target 是 Java 8，但 `Forwarder` 对声明为 `List` 的候选列表调用 `removeFirst()`。该方法并非 Java 8 的 List API。source/target 设置不保证编译时不会引用高版本 JDK API，因此 README 的 Java 8+ 声明不能仅凭编译参数成立。

**整改方向**：先确定真实最低运行 JDK；若继续支持 Java 8，使用 Java 8 可用的 Deque 或索引，不依赖高版本集合 API，并在目标 JDK 上构建/运行测试。

### 3.8 配置语义需统一

`ModelApiConfig` 同时保存入口协议、路径、消费者 API Key 和模型目录；`ServiceConfig` 实际表达 Provider。配置字段 `protocol` 当前既被用作 Provider 协议选择，又没有插件 Driver Registry 的实际绑定。

**整改方向**：保留 YAML 的简洁性，但在内部对象中明确 Client API Protocol、Provider Driver ID、Provider 实例和 Model Definition 的不同语义。不要为了概念拆分而增加无意义的多层配置文件。

## 4. README 与交付说明整改

README 至少有以下过期或不准确内容：

- 声称上游调用由 Feat AI ChatModel 承担；当前代码使用 Feat Core HttpClient。
- 架构图和模块树使用 `server`，实际源码目录为 `controller`。
- 将 Anthropic/Gemini/Ollama 等适配描述为当前 provider 层结构，但当前 ConfigLoader 只接受 `openai`。
- 快速开始称数据面主链路已可运行，但 Forwarder 的响应回调仍为空，不能据此宣称请求完整可用。
- 构建说明提到 Feat AI 直接依赖，但 pom 注释说明代码不再直接引用 Feat AI。

**整改方向**：核心链路通过端到端验收后，再统一更新 README；此前先标注准确的开发状态，避免宣传超过实际能力。

## 5. 推荐整改顺序

### 阶段 A：核心模型与职责收敛
1. 明确 ProviderConfig、ModelDefinition、RouteCandidate、RoutePlan 的最小语义。
2. 将模型解析/候选生成从 ModelApiHandler 移出。
3. 确认 Candidate 无引用后删除，避免 RouteStrategy 与 Candidate 双轨。
4. 明确 API Handler 与 Execution 的输入输出契约。

### 阶段 B：Provider Runtime 闭环
1. Provider Registry 启动时创建并注册配置中声明的连接。
2. 明确 Driver 与 Feat HttpClient 的关系。
3. 统一连接池、共享 I/O 线程组和关闭生命周期。
4. 对配置引用缺失、创建失败和关闭异常增加测试。

### 阶段 C：执行状态机闭环
1. 定义请求状态、候选尝试、响应提交、取消和终态。
2. 完成非流式响应头/体透传与有界缓冲。
3. 完成 SSE 原始事件透传与首包后禁止切换 Provider。
4. 完成超时、可重试错误、候选耗尽和客户端断连。
5. 对每条终止路径验证 future 只完成一次。

### 阶段 D：插件契约与文档校准
1. 在核心接口稳定后确定 Provider Driver SPI。
2. API Protocol SPI 只在确有第二种客户端入口需求时实现。
3. Router、Policy、Observability 保持内置，暂不做外部 SPI。
4. 明确插件元数据和版本校验；首版只加载管理员信任的插件。
5. 更新 README、配置示例与架构文档，使描述与代码一致。

## 6. 本阶段明确不做

- 不立即创建完整 Plugin Manager、插件市场或热插拔机制。
- 不引入 Redis、数据库、消息队列、配置中心或微服务。
- 不为了目录对齐而一次性搬迁全部类。
- 不在转发闭环未验收前宣称 M1 主链路完成。
- 不在未确定 JDK 基线前调整所有集合实现。

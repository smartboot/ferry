# 插件 API 与运行时

## 1. 目标与非目标

插件机制用于让 Ferry 在稳定边界上增加 Provider 适配、客户端协议入口以及少量可替换策略。插件不是业务核心，也不是让所有内部类可替换的通用框架。

M1 先定义契约与装载约束；是否立即开放外部 JAR、是否随首版交付插件包，应以核心 API 稳定性和真实扩展需求为准。架构上区分 Protocol Adapter 与 Provider Driver，但不代表 M1 必须实现跨协议转换插件。

## 2. 扩展类型与边界

| 扩展类型 | 所处阶段 | 契约职责 | M1 |
|---|---|---|---|
| API Protocol | 请求接入/响应输出 | 识别入口协议、解析请求、格式化协议错误与响应 | 内置 OpenAI-compatible |
| Protocol Adapter | Gateway 执行路径 | 客户端与上游协议不同时，进行请求/响应双向语义转换 | 暂不实现 |
| Provider Driver | 上游执行 | 生成上游请求、处理鉴权/协议差异、读取上游响应 | 内置 OpenAI-compatible |
| Router | 路由决策 | 根据 RouteContext 返回候选计划 | 内置固定权重路由，不开放第三方 SPI |
| Policy | 路由前治理 | 允许、拒绝或限流，并给出标准结果 | 核心内置最小策略，暂不开放 SPI |
| Observability | 生命周期旁路 | 接收脱敏事件/指标，不修改请求结果 | 日志优先，SPI 后续评估 |

API Protocol、Protocol Adapter 和 Provider Driver 不应合并为一个“厂商插件”。它们分别描述客户端看到的协议、跨协议语义转换，以及如何调用具体上游协议。也不把 Storage、缓存、计费、控制台等全部提前定义成插件类型。未来出现可独立替换的真实需求时，再增加扩展点。

## 3. Protocol Adapter 与 Provider Driver 分离

- **API Protocol** 面向 Ferry 的调用方，定义客户端看到的路径、请求和响应。
- **Protocol Adapter** 仅在客户端协议与上游协议不兼容时介入，负责两端请求和响应的语义转换。
- **Provider Driver** 面向上游，定义如何调用某类上游服务，包括请求格式、认证方式及响应读取。
- **Provider** 是配置实例，不是插件类。
- **Provider Runtime** 负责连接池、超时、并发控制和生命周期；Driver 不自行创建一套全局连接池。

例如，OpenAI-compatible 客户端访问 Anthropic 上游时，入口由 OpenAI API Protocol 解析，Protocol Adapter 将请求转换为 Anthropic Messages 语义，Anthropic Provider Driver 负责上游调用，返回后再由 Adapter 转换为客户端所需的 OpenAI 响应格式。

而 OpenAI-compatible 客户端访问 OpenAI-compatible 上游时，不应为了复用转换层而先构造通用消息对象。应走透明代理路径，保留原始请求和响应，仅改写必要字段。

同一个 Provider Driver 可以被多个 Provider 实例复用。多个品牌上游只要兼容 OpenAI API，就可共用 OpenAI-compatible Driver。只有协议行为确实不同才增加新 Driver。

## 4. 契约设计原则

最终 Java 接口应遵守以下原则，具体签名在真实第二协议需求明确后再定：

1. 输入输出对象由 Ferry 定义，避免插件依赖内部 Controller、Feat Request 或私有实现类。
2. 通过不可变上下文传递必要信息；敏感凭证按需提供，不把整个配置对象或密钥库暴露给插件。
3. 插件返回结果，不直接操作客户端连接、不控制 future、不管理重试和取消。
4. 透明代理路径允许原始字节/事件透传；跨协议路径才使用明确的协议语义对象。不要强制两条路径共用一个过度通用的消息模型。
5. 请求/响应体应支持流式处理。协议转换需要明确处理 SSE 事件映射、工具调用增量、usage、错误和结束事件。
6. 契约只暴露稳定且确有跨实现价值的能力，不暴露内部缓存、线程池、路由表等可变状态。
7. 失败语义由扩展点定义，不能用一个含糊的通用异常策略覆盖所有插件。

## 5. 插件发现与装载

建议的首阶段机制：

- Java SPI（`ServiceLoader`）发现插件入口；
- 外部插件以 JAR 放入约定目录；
- 启动时创建插件实例、读取元数据、校验 API 兼容范围与扩展类型；
- 注册到类型化 Registry；
- 初始化 Provider Runtime 后再启动 HTTP 服务；
- 运行期不支持热插拔。

插件元数据至少声明：稳定 ID、插件版本、Ferry Plugin API 兼容范围、扩展类型、配置 Schema 版本。不要仅靠类名或 JAR 文件名识别插件。

首阶段不强制独立 ClassLoader。若插件 API 未来稳定并出现依赖冲突，再为每个插件引入隔离 ClassLoader。ClassLoader 隔离不是安全沙箱。

## 6. 生命周期

建议生命周期顺序：

1. discover：发现插件描述与实现；
2. validate：检查 ID 冲突、API 兼容性、必需依赖和配置；
3. create：构造扩展实现；
4. initialize：传入只读 PluginContext；
5. register：注册到对应 Registry；
6. start：启动插件资源；
7. stop：关闭服务时逆序停止并释放资源。

不要要求每个扩展都实现一套复杂的通用生命周期接口。如果某类扩展无状态且无需资源管理，可采用更简单的构造/注册契约。

## 7. 失败策略

| 扩展类型 | 默认失败处理 |
|---|---|
| API Protocol | 启动失败；请求无法安全解析/响应 |
| Protocol Adapter | 对引用该转换路径的模型/路由标记不可用；不能静默退化为透传 |
| Provider Driver | 对引用该 Driver 的 Provider 标记不可用；启动期缺失必需 Driver 应失败 |
| Router | 路由决策失败时返回明确网关错误；不能静默随机放行 |
| Policy | fail-closed；策略无法判断时不默认放行 |
| Observability | fail-open；记录告警但不得影响模型请求 |

插件异常必须被边界捕获并转换为 Ferry 定义的错误，不允许把插件异常栈或内部信息直接返回给客户端。

## 8. 安全边界

Java SPI 和 ClassLoader 不能限制恶意代码访问文件、网络、进程或 JVM 内存。第一阶段只应加载管理员明确安装且可信的插件 JAR，并在文档中明确其与 Ferry 进程同等权限。

若未来要支持不可信第三方插件，必须采用独立进程/容器等隔离执行模型，并定义 IPC、权限和资源限制；不能把“独立 ClassLoader”宣传为沙箱。

## 9. 版本兼容

插件 API 应独立版本化。启动时校验插件声明的兼容范围；不兼容插件拒绝加载。优先增加新接口/可选能力，避免破坏性修改已有契约。真正稳定前不承诺跨大版本二进制兼容。

## 10. M1 最小范围

- 内置 OpenAI-compatible API Protocol。
- 内置 OpenAI-compatible Provider Driver。
- 同协议请求走透明代理，保留原始 JSON 与 SSE 语义。
- 跨协议 Protocol Adapter 暂不实现，待第二种协议需求明确后定义最小契约。
- 内置权重路由与明确的候选降级规则。
- 插件 API 包与元数据格式先保持小而稳定。
- 可选实现 SPI 启动发现；不做热插拔、插件市场、复杂依赖解析或安全沙箱。
- Router、Policy、Observability 暂不强制外部插件化。

# Ferry 架构总览

> 状态：架构基线草案  
> 适用范围：Ferry 0.x / 单 JVM 部署  
> 本文定义目标边界；当前源码是否符合，见后续架构差距审计。

## 1. 产品定位

Ferry 是面向 **Java 中台** 的 AI 网关，用于**统一收口企业所有业务的模型调用**。它统一承接业务应用的模型请求，提供协议入口、模型映射、上游选择、可靠转发，以及逐步增加的鉴权、配额和观测能力。

Ferry 不负责模型推理，不替代通用 API Gateway / Ingress，也不以微服务平台为目标。第一阶段是一个可独立运行的 Java 进程，优先保证数据面正确、稳定、低开销。

产品方向、能力优先级与阶段目标见 [产品定义与路线图](../product/definition-and-roadmap.md)。

## 2. 架构原则

1. **数据面优先**：请求接入、路由、转发、流式回写和取消是核心路径。
2. **透明优先**：客户端与上游协议兼容时，尽量保留原始 JSON 字段、未知扩展字段和 SSE 字节/事件语义；只修改明确需要修改的字段。
3. **按需转换**：只有客户端协议与上游协议不兼容时，才进入协议转换路径；不让通用消息对象成为所有请求的必经层。
4. **协议与供应商分离**：客户端 API Protocol、跨协议 Adapter、Provider Driver 是不同职责，不按厂商名称绑定。
5. **核心闭环**：认证、路由决策、重试边界和响应完成由 Ferry 核心负责，插件不能绕过核心生命周期。
6. **扩展有边界**：只在稳定、可验证的扩展点开放插件，不把每个内部类都变成 SPI。
7. **单体先行**：一个 JVM、一个部署单元；包按业务能力划分，不提前拆 Maven 子模块。
8. **真实依赖**：服务端与上游 HTTP 使用 Feat 已有能力；不自造框架 API，不强制把 Feat AI ChatModel 放入透明代理链路。
9. **按需引入基础设施**：M1 不依赖 Redis、消息队列、配置中心、Kubernetes 或外部数据库。

## 3. 逻辑架构

```
客户端
  │
  ▼
API Protocol（OpenAI-compatible / Anthropic Messages ...）
  │  入口协议解析、认证上下文、请求边界
  ▼
Gateway Core
  ├─ Authentication
  ├─ Model Catalog
  ├─ Router
  ├─ Policy（按需）
  └─ Execution（重试、取消、收尾）
  │
  ├─────── 协议兼容 ────────┐
  │                         ▼
  │                  Transparent Proxy
  │                  原始请求/响应尽量透传
  │                         │
  └─────── 协议不兼容 ─────├
                            ▼
                    Protocol Adapter
                    请求与响应双向转换
                            │
                            ▼
                    Provider Driver
                    上游协议、认证与调用
                            │
                            ▼
                       上游模型服务

旁路：配置加载 / 插件发现 / 日志与指标 / 管理入口（后续）
```

这是逻辑边界，不代表每个方框都必须成为独立模块或独立服务。透明代理与协议转换是两条执行路径，不是要求每个请求都先转换成统一模型再重新序列化。管理能力未来可与数据面同进程运行，但不得在每次请求中访问管理界面或执行慢速管理操作。

## 4. 核心职责边界

| 部分 | 负责 | 不负责 |
|---|---|---|
| API Protocol | 客户端路径、协议解析、客户端错误与响应格式 | 选择具体上游、实现供应商连接 |
| Gateway Core | 身份、模型解析、路由决策、策略执行、重试与取消规则 | 供应商协议细节、客户端协议转换细节 |
| Transparent Proxy | 同协议下保留原始请求/响应语义，仅执行必要改写 | 跨协议语义映射 |
| Protocol Adapter | 不同客户端/上游协议之间的请求与响应双向转换 | Provider 连接池、核心重试状态机 |
| Provider Runtime | 上游地址、凭证、连接生命周期、超时与并发控制 | 客户端身份与公开模型名 |
| Provider Driver | 某类上游协议的请求构造、鉴权与响应读取 | 客户端入口协议、路由和重试决策 |
| Extension Runtime | 发现、校验、注册、生命周期协调 | 接管核心请求状态机 |
| Management（后续） | 配置管理、密钥管理、使用记录查询 | 直接参与每个请求的转发 |

## 5. 客户端协议、转换与 Provider 的关系

必须区分以下概念：

- **客户端 API Protocol**：客户端调用 Ferry 的协议，例如 OpenAI-compatible、Anthropic Messages。它决定入口路径、请求语义和客户端响应格式。
- **Protocol Adapter**：当入口协议与上游协议不兼容时，负责请求和响应的双向语义转换。它不是某个厂商的专属驱动。
- **Provider**：一个具体上游接入实例，包含 base URL、凭证引用、超时、并发限制等连接配置。
- **Provider Driver**：如何与某类上游服务交互的能力，包括上游协议格式、鉴权头和必要的供应商差异处理。

典型组合：

| 客户端入口 | 上游协议 | 处理路径 |
|---|---|---|
| OpenAI-compatible | OpenAI-compatible | 透明代理 |
| Anthropic Messages | Anthropic Messages | 透明代理 |
| OpenAI-compatible | Anthropic Messages | Protocol Adapter |
| Anthropic Messages | OpenAI-compatible | Protocol Adapter |

同一个 Provider Driver 可以服务多个 Provider 实例；多个不同厂商也可能都使用 OpenAI-compatible Driver。客户端协议与上游协议也不必相同。

已实现两种客户端入口协议（OpenAI-compatible、Anthropic Messages）与两种上游协议的任意组合：同协议走透明代理路径（保留原始请求/响应字节与 SSE 事件语义）；跨协议走 Protocol Adapter（`protocol/adapter`：非流式语义转换 + 流式逐事件转换，无法无损映射的语义明确报错）。跨协议转换范围刻意克制（文本消息、system、采样参数、stop、usage），不建立庞大的通用消息模型。

## 6. 推荐代码包边界

```
tech.smartboot.ferry
├── api
│   ├── openai              # 客户端 OpenAI-compatible 入口
│   └── common              # API 公共上下文/错误（确有复用时）
├── gateway
│   ├── auth                # 认证与访问控制
│   ├── model               # 公开模型定义与解析
│   ├── routing             # 候选生成与路由算法
│   ├── policy              # 请求策略（按需）
│   └── execution           # 转发状态机、重试、取消、收尾
├── protocol
│   ├── adapter             # 跨协议转换（按需引入）
│   └── openai              # OpenAI 协议语义（确有独立复用时）
├── provider
│   ├── config              # Provider 配置
│   ├── runtime             # 实例、连接池、生命周期
│   └── driver              # 上游协议驱动
├── extension
│   ├── api                 # 稳定插件契约
│   └── runtime             # 发现、校验、注册、生命周期
├── config                  # 配置加载与校验
└── bootstrap               # Feat Cloud 装配与启动
```

目录是职责边界，不要求立即搬迁所有现有类。不要为了预留目录而创建空模块；跨协议转换尚未实现时，不必提前创建空的 adapter 包。不要同时保留 controller/core/server 等含义重叠的长期层次；源码映射阶段再决定迁移顺序。

## 7. 部署形态

M1：一个可执行 JAR、一个 JVM、启动时加载静态配置。上游连接池按 Provider 实例复用，由 Ferry 统一管理关闭。插件（若启用）只在启动阶段发现和加载。

不承诺热插拔、集群状态同步或第三方插件沙箱。未来如出现多实例、共享配额或高可用的明确需求，再引入外部状态设施。

## 8. 不属于 M1 的架构承诺

- 多进程/微服务拆分；
- Redis、消息队列、服务发现和配置中心；
- 动态热加载/热卸载插件；
- 任意第三方代码的安全沙箱；
- 通用规则引擎、复杂工作流；
- 强制所有请求经过 Feat AI ChatModel；
- 为每一种插件类型建立独立 Maven 模块；
- 在没有跨协议需求时提前实现通用消息中间模型。

## 9. 相关文档

- [产品定义与路线图](../product/definition-and-roadmap.md)
- [请求生命周期](request-lifecycle.md)
- [配置模型](configuration.md)
- [插件 API 与运行时](plugin-api.md)
- [架构决策记录](decisions.md)
- [当前源码映射与架构差距](source-mapping.md)

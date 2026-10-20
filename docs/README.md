# Ferry 文档

> Ferry 是给 Java 团队用的 AI 网关。文档按"一篇一个主题"组织，任何一篇超过 150 行就拆。

## 从哪里开始

| 你是 | 建议阅读顺序 |
|---|---|
| 第一次听说 Ferry | [根目录 README](../README.md) → [01 总体架构](01-architecture.md) |
| 要做架构评审 | [01](01-architecture.md) → [02 服务端](02-server.md) → [03 Provider](03-provider.md) → [04 流式](04-streaming.md) |
| 要动手实现 | 上面四篇 → [ADR 决策记录](adr/README.md) |
| 要运维部署 | [08 运行时](08-runtime.md) |
| 要评估风险与排期 | [09 路线图](09-roadmap.md) |

## 文档地图

| # | 文档 | 内容 | 状态 |
|---|---|---|---|
| 01 | [总体架构](01-architecture.md) | 定位、边界、分层、模块、请求链路 | 稳定 |
| 02 | [服务端：Feat Cloud](02-server.md) | 装配、路由边界、异步响应、请求体读取 | 稳定 |
| 03 | [Provider：Feat AI](03-provider.md) | ChatOptions、Provider 策略、扩展厂商 | 稳定 |
| 04 | [流式代理](04-streaming.md) | 零缓冲、背压、断连取消、usage、保真 | 草案 |
| 05 | [路由与容灾](05-routing.md) | 别名、策略、熔断、降级边界 | 草案 |
| 06 | [插件与配额](06-plugins-quota.md) | Filter 契约、执行顺序、预扣结算 | 草案 |
| 07 | [缓存与内容安全](07-cache-guard.md) | 语义缓存、流式检测、MCP 托管 | 草案 |
| 08 | [运行时](08-runtime.md) | 配置热更新、可观测、部署、安全、信创 | 草案 |
| 09 | [路线图与风险](09-roadmap.md) | 里程碑、风险登记、上游待办 | 草案 |
| 10 | [待明确问题](10-open-questions.md) | 阻塞项、架构项、收尾项，逐条决策 | 持续更新 |
| — | [ADR](adr/README.md) | 影响面大的技术决策，一条一篇 | 持续更新 |

## 写作约定

1. **一篇一主题**：标题就是结论，读者扫标题能判断要不要读。
2. **决策进 ADR，细节进设计文档**：设计文档写"怎么做"，ADR 写"为什么这么选、放弃了什么"。
3. **先改文档再改代码**：代码与文档不一致时，以文档为准，或者先改文档。
4. **每篇都有导航**：顶部面包屑 + 上下篇，底部"相关文档"，不制造孤岛。
5. **不写没验证的数字**：性能数据必须来自 `ferry-bench` 实测，并注明环境。

## 目录结构

```
docs/
├── README.md                 # 本文件：文档地图与约定
├── 01-architecture.md        # 定位、架构、模块、链路
├── 02-server.md              # Feat Cloud 服务端
├── 03-provider.md            # Feat AI Provider
├── 04-streaming.md           # 流式代理
├── 05-routing.md             # 路由与容灾
├── 06-plugins-quota.md       # 插件与配额
├── 07-cache-guard.md         # 缓存与内容安全
├── 08-runtime.md             # 配置、可观测、部署、安全
├── 09-roadmap.md             # 里程碑与风险
└── adr/                      # 架构决策记录
    ├── README.md
    ├── 0001-config-snapshot.md
    ├── 0002-data-plane-router.md
    ├── 0003-streaming-fidelity.md
    └── 0004-quota-single-node.md
```

## 文档与代码的对应

| 文档 | 主要落地位置（单模块内的包） |
|---|---|
| 02 | `server` |
| 03 | `provider` |
| 04 | `provider` + `server` |
| 05 / 06 / 07 | `core`、`plugin` |
| 08 | `core`（配置与快照）+ 根 `pom.xml` |

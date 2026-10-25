# 01 · 总体架构

> [Ferry 文档](README.md) › 总体架构
>
> 下一篇：[02 服务端：Feat Cloud](02-server.md)

## 1.1 定位

Ferry 是**面向 Java 技术栈的 AI 流量网关**。核心不是"转发 HTTP"，而是"治理 LLM 调用"：

- **协议归一**：对外一个 OpenAI 兼容协议，对内适配多家模型；
- **成本可控**：按 token 计量、配额前置、账单可对；
- **质量可观测**：延迟、错误率、首字节时间；
- **安全可审计**：谁、在什么时候、调了哪个模型、花了多少 token。

| 属于 Ferry | 不属于 Ferry |
|---|---|
| 模型调用的接入、路由、计量、审计 | 模型推理服务本身 |
| OpenAI 协议兼容与上游适配 | K8s Ingress / 南北向流量网关 |
| 租户 / Key / 配额管理 | 通用规则引擎、业务流程编排 |
| MCP 工具的暴露与聚合 | 物联网设备接入（smart-mqtt 负责） |

一句话：**Higress 管入口，Ferry 管模型调用。**

## 1.2 与 Feat 的关系

服务端用 **Feat Cloud**（进程、路由、Bean 注入、AIO 异步），上游调用用 **feat-core** 的 `HttpClient`
（协议同构下做透明 body 转发，见 [ADR-0008](adr/0008-transparent-body-forwarding.md)）。
Ferry 自己只写"选路 + 转发 + 治理"，框架已有的能力不重写；框架缺的部分登记为上游需求
（[09 §9.4](09-roadmap.md)）——这个项目的另一个目的就是反向打磨 Feat。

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
| 接入层 | **Feat Cloud**（`FeatCloud.cloudServer` + `/*` 返回 `RouterHandler`） | 进程、路由、Bean、异步响应 | [02](02-server.md) |
| 治理层 | Ferry `core`（配置快照）＋ `ApiRoute` 的选路（`decide` 纯函数） | 选路；鉴权 / 配额 / 缓存 / 内容安全 / 审计为 M2+ | [05](05-routing.md) |
| 转发层 | Ferry `server.proxy` | 请求解析、候选降级、透明写回 | [03](03-provider.md)、[04](04-streaming.md) |
| 上游层 | **feat-core** `HttpClient`（按 service 池化） | 连接、鉴权头、超时；body 原样搬运 | [03](03-provider.md) |

## 1.5 数据流

```
客户端
  │  POST /v1/chat/completions
  ▼
Router（Feat Cloud 装配）
  │  /* 命中 → 返回 RouterHandler → AsyncBodyReadUpgrade（body 异步攒入缓冲）
  ▼
ChatRoute（RouterHandler，数据面入口）        ← 事件线程，不阻塞
  │  目前不放治理逻辑；鉴权/配额/缓存按 Filter 链在 M2+ 接进来
  ▼
ApiRoute（一个模型 API 一个子路由）
  │  base-path 命中 → 鉴权/端点裁决（头阶段）→ model 精确匹配 → decide 展开变体池 → 按候选转发
  ▼
HttpClient.post("/chat/completions")（按 service 池化，连接复用）
  │  请求体只改写 model，其余原样；URL、鉴权头、超时由网关拼装
  ▼
逐 chunk 写下游 + flush（不阻塞，SSE 不切帧）
  ├─ 正常结束：上游 [DONE] 透传 → future.complete(null)
  └─ 连接断开：RouterHandler#onClose → 停止写回 + close 上游连接（取消生成）
```

全链路只有 `CompletableFuture` 与回调，**不出现 `.get()` / `.join()`**，见 [ADR-0005](adr/0005-async-end-to-end.md)。

## 1.6 技术底座

| 能力 | 用什么 |
|---|---|
| HTTP 服务 / 路由 / Bean | Feat Cloud（`@Controller`、`@RequestMapping`、`registerBean`） |
| 并发模型 | Feat 原生异步：`CompletableFuture` + 回调，两端用 `whenComplete` 串联（[ADR-0005](adr/0005-async-end-to-end.md)） |
| 数据面入口 | `@RequestMapping("/*")` 返回 `RouterHandler` 单例，保留 `onClose`（[ADR-0002](adr/0002-data-plane-router.md)） |
| 上游调用 | feat-core `HttpClient`（按 service 池化）透明 body 转发（[ADR-0008](adr/0008-transparent-body-forwarding.md)） |
| 消息结构 | 不经实体：请求体除 `model` 外原样透传，`tool_calls` / 多模态 / 未知字段全部存活 |
| 序列化 | fastjson2（与 Feat 一致） |
| 配置 | snakeyaml + 不可变快照（[ADR-0001](adr/0001-config-snapshot.md)） |

## 1.7 工程结构：一个模块，按包分层

```
ferry/
├── pom.xml
├── src/main/java/tech/smartboot/ferry/
│   ├── Ferry.java                # 启动入口：加载配置、装配、listen
│   ├── core/
│   │   ├── config/               # ConfigLoader / 快照 / 配置实体
│   │   └── route/                # Candidate（选路逻辑在 server 的 ApiRoute#decide，返回候选链）
│   ├── provider/                 # 上游共享 I/O 线程组
│   └── server/                   # 控制器、RouterHandler、转发与响应
├── src/main/resources/feat.yaml  # Feat Cloud 自身配置
├── src/test/java/                # 单测 + mock 上游端到端
├── conf/ferry.yaml               # 业务配置示例
└── docs/
```

包级依赖规则：

| 包 | 可以依赖 | 禁止依赖 |
|---|---|---|
| `core` | JDK、fastjson2 | feat-cloud、`server` |
| `provider` | `core`、feat 的 HTTP 客户端 | feat-cloud、`server` |
| `server` | `core`、`provider`、feat-cloud | — |

`core` 不碰框架，配置解析与选路（`ApiRoute#decide` 是纯函数）都能完全脱网单测；`server` 只保留一个 `Forwarder` 承担转发，
链路上的可变状态都在它的 `Ctx` 里。

## 1.8 请求链路

### 非流式

```
Client → Router → ModelApiHandler → Forwarder → HttpClient#post
       → 上游响应缓冲完整 → 原样写回 + X-Ferry-* → future.complete(null)
```

### 流式

```
Client → Router → ModelApiHandler → Forwarder → HttpClient#post
       → onResponseBody 逐 chunk → 原样写 + flush（首个 chunk 时提交响应头）
       → 上游 [DONE] 透传 → future.complete(null)
```

流式的四条铁律见 [04 流式代理](04-streaming.md)。

## 1.9 关键决策索引

| 决策 | 结论 | 记录 |
|---|---|---|
| 服务端框架 | Feat Cloud，不裸写 feat-core | 本文 §1.4 |
| 数据面入口 | `/*` 返回 `RouterHandler`，不在控制器里直接处理 | [ADR-0002](adr/0002-data-plane-router.md) |
| 配置模型 | 不可变快照，整份替换 | [ADR-0001](adr/0001-config-snapshot.md) |
| 上游调用 | 协议同构下透明 body 转发（feat-core `HttpClient`，按 service 池化） | [ADR-0008](adr/0008-transparent-body-forwarding.md) |
| 配置结构 | 模型 API 关联多 provider 变体（对标阿里云 AI 网关） | [ADR-0007](adr/0007-model-api-config.md) |
| 流式解析 | 自建 `StreamPublisher` → `ChatModel` → 透明转发（均已被 0008 取代） | [ADR-0003](adr/0003-streaming-fidelity.md)、[ADR-0006](adr/0006-chatmodel-data-plane.md) |
| 限流 | 先单机，Redis 后置 | [ADR-0004](adr/0004-quota-single-node.md) |
| 并发模型 | 全链路异步，禁止阻塞 I/O 线程 | [ADR-0005](adr/0005-async-end-to-end.md) |

---

**相关文档**：[02 服务端](02-server.md) ｜ [03 Provider](03-provider.md) ｜ [09 路线图](09-roadmap.md)

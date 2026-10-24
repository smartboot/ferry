# 05 · 路由与容灾

> [Ferry 文档](README.md) › 路由
>
> 上一篇：[04 流式代理](04-streaming.md) ｜ 下一篇：[06 插件与配额](06-plugins-quota.md)

实现在 `core/route/ModelRouter` 与 `core/config` 的入口匹配，`decide(api, model)` 是纯函数，
所以选路逻辑可以完全脱网单测。配置结构对标阿里云 AI 网关的 Model API（[ADR-0007](adr/0007-model-api-config.md)）。

## 5.1 模型 API 与变体池

配置以**模型 API** 为中心（阿里云 Model API）：

- **路由 URL** = `base-path` + 协议默认路由。openai 协议下是
  `{base-path}/v1/chat/completions`、`{base-path}/v1/completions`、`{base-path}/v1/models`；
- 同一 `base-path + 路径`只能归属一个模型 API（**路径唯一性**，配置加载时校验）；
- 路由在装配期注册进 `ChatRoute` 的**内部 Router**（一个模型 API 一个 `ApiRoute` 子路由，
  请求进来时 `Router#match` 直接命中，见 [02 §2.2](02-server.md)）——数据面不做路径前缀匹配；
- 命中入口后，请求体的 `model` 与 `models[].name` **精确匹配**——未声明的名字回 404
  （错误信息列出该入口可用模型），不静默改路；
- 命中条目的**变体池**就是候选链：`service + model + weight`，`model` 省略则与条目同名
  （透传语义）。**一个模型名由多家提供**是常态。

```yaml
model-apis:
  - name: chat                 # API 名
    base-path: /               # 入口路径（根）
    first-token-timeout: 60s   # 首包超时，0 = 不启用
    models:
      - name: qwen-plus
        providers:             # 变体池：按 weight 分流，失败自动切池内下一个
          - service: qwen
            weight: 100
          - service: private
            model: qwen2-72b-instruct
            weight: 30
    fallback:                  # 池子全挂后依次尝试（按序，可复用同一服务）
      - service: deepseek
        model: deepseek-chat
```

换供应商只改变体池，业务代码不动——这是模型 API 的全部意义。

## 5.2 变体选择

变体池的选主算法是**加权随机**（权重默认 100），其余变体按权重降序排成降级链。
第一个成功的变体就是这次请求的结果。

通配符匹配（`qwen-*`）、按观测指标选优（latency-first）、智能路由（`auto/cheap`）
是 M2 的事，不进配置——配了不生效比缺功能更糟。价格 / cost-first 属 M3 计量。

## 5.3 降级边界

**只有"尚未向客户端提交响应头"时才能降级。**

| 状态 | 可做的事 |
|---|---|
| 未提交响应头 | 换下一个变体、改状态码、返回错误体 |
| 已提交响应头、未写完 | 发 `data: {"error":...}` + `[DONE]`，断开 |
| 已写完 | 什么都不做 |

流式请求一旦开始输出内容，**禁止重试**——重试会让客户端收到两段拼接的答案。

降级链 = 变体池降级序 + `fallback` 逐条解析（最多 3 跳，同候选去重）。
`fallback` 的 `model` 省略 = 沿用请求命中的模型名。每个候选只试一次，
全部失败回 502，`message` 带最后一个上游的错误。

**首包超时**（`first-token-timeout`）也走这条降级链：流式第一个字节
（非流式取响应到达）超过时限即视为本次尝试失败。已提交响应头的请求不打断。

## 5.4 熔断与健康检查（未实现）

设计上要做，M2 落地：

- 粒度 `service + model`（变体），不按 service 整体熔断（同一家不同模型可用性差异很大）；
- CLOSED →（错误率 > 50%，样本 > 20）→ OPEN，30s 后 HALF_OPEN，半开成功 3 次回 CLOSED；
- OPEN 期间该变体直接跳过，走 fallback；
- 状态本地维护，不跨节点同步——跨节点会引入新的共识问题，收益不抵成本；
- 主动健康检查用 `GET /models`（轻量、不烧 token），失败 3 次摘除。

现在没有这些，失败只靠"本次请求换下一个变体"，上一个请求的失败不会影响下一个请求的选择。

## 5.5 排障

响应头 `X-Ferry-Provider` / `X-Ferry-Model` / `X-Ferry-Route`
（`api=chat model=qwen-plus chain=qwen/qwen-plus>private/qwen2-72b-instruct>`），
一眼能定位"走的哪个入口、什么模型、有哪些变体、这一跳打到哪一家"。

---
**相关文档**：[01 总体架构](01-architecture.md) ｜ [06 插件与配额](06-plugins-quota.md) ｜ [ADR-0007](adr/0007-model-api-config.md)

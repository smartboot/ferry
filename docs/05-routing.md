# 05 · 路由与容灾

> [Ferry 文档](README.md) › 路由
>
> 上一篇：[04 流式代理](04-streaming.md) ｜ 下一篇：[06 插件与配额](06-plugins-quota.md)

实现在 `core/route/ModelRouter`，`decide(model, path, headers)` 近乎纯函数（只多读一份延迟统计），
所以选路逻辑可以完全脱网单测。

## 5.1 模型别名

业务侧只认语义，不认厂商：

| 别名 | 含义 |
|---|---|
| `auto` | 交给路由策略在全部 `provider × model` 里挑 |
| `fast` / `cheap` / `strong` | 同上，名字给业务看，决定策略的是路由配置里的 `strategy` |
| 具体模型名 | 直连：只取声明了该模型的 provider |

别名是**有限集合**，写死在 `ALIASES` 里。不这么做的话，客户端写错模型名会被静默路由到别的模型，
比 404 难查得多——所以未知模型名回 404，不回落到默认路由。

换供应商只改网关配置，业务代码不动——这是别名机制的全部意义。

## 5.2 策略

`strategy` 决定候选顺序，第一个成功的上游就是这次请求的结果：

| 策略 | 算法 | 适用 |
|---|---|---|
| `cost-first`（默认） | `price.input + price.output` 升序，同价按 weight 降序 | 成本敏感 |
| `latency-first` | 首字节 EWMA 升序，无数据的排前面（让它先跑一次） | 交互场景 |
| `weight` | 按 provider 权重加权随机出主选，其余按权重排 | 多供应商分流 |
| `canary` | `x-ferry-user`（其次 `authorization`）hash 稳定分桶 | 新模型灰度 |
| `priority` | 配置顺序 | 主备关系 |

`weight` / `canary` 的权重是**provider 级**的：一个 provider 声明 3 个模型，不该因此拿到 3 倍流量。
`latency-first` 的 EWMA α=0.2，约等于最近 5 次请求的加权平均——窗口太短会被抖动带偏，
太长对新模型不公平。

## 5.3 降级边界

**只有"尚未向客户端提交响应头"时才能降级。**

| 状态 | 可做的事 |
|---|---|
| 未提交响应头 | 换下一个候选、改状态码、返回错误体 |
| 已提交响应头、未写完 | 发 `data: {"error":...}` + `[DONE]`，断开 |
| 已写完 | 什么都不做 |

流式请求一旦开始输出内容，**禁止重试**——重试会让客户端收到两段拼接的答案。

降级链 = 策略排序结果 + `routes[].fallback` 里声明的 provider（最多 3 跳，同候选去重）。
每个候选只试一次，全部失败回 502，`message` 带最后一个上游的错误。

## 5.4 熔断与健康检查（未实现）

设计上要做，M2 落地：

- 粒度 `provider + model`，不按 provider 整体熔断（同一家不同模型可用性差异很大）；
- CLOSED →（错误率 > 50%，样本 > 20）→ OPEN，30s 后 HALF_OPEN，半开成功 3 次回 CLOSED；
- OPEN 期间该组合直接跳过，走 fallback；
- 状态本地维护，不跨节点同步——跨节点会引入新的共识问题，收益不抵成本；
- 主动健康检查用 `GET /models`（轻量、不烧 token），失败 3 次摘除。

现在没有这些，失败只靠"本次请求换下一个候选"，上一个请求的失败不会影响下一个请求的选择。

## 5.5 配置示例

匹配维度三个，全部满足才命中；规则**按顺序**匹配，第一条命中的生效——所以带 header 的窄规则必须排在前面。

| 维度 | 含义 |
|---|---|
| `match.path` | 路径，支持末尾 `*` |
| `match.model` | 请求体里的 `model` 必须等于它；不写表示不限 |
| `match.header` | 指定的请求头逐一相等 |

`match.model` 不是可选项而是必需品：一条只写了 `path: /v1/chat/completions` 的默认路由，
会把"具体模型名直连"一起吞掉——客户端明明写了 `deepseek-chat`，却被静默改写成 `auto`。

```yaml
routes:
  # 窄规则在前：model=auto 且带 x-ferry-alias: fast 的请求走低延迟通道
  - name: fast-lane
    match:
      path: /v1/chat/completions
      model: auto
      header:
        x-ferry-alias: fast
    model: qwen-turbo
    strategy: latency-first

  # 默认：只接管 model=auto，具体模型名仍然直连
  - name: default
    match:
      path: /v1/chat/completions
      model: auto
    model: auto
    strategy: cost-first
    fallback: [qwen, deepseek, private]
```

`routes[].model` 是**目标**：写具体模型名就是把别名指到它；写 `auto` 这类别名则由策略在全部
`provider × model` 里挑。命中后网关会把请求体里的 `model` 改写成上游真实模型名，客户端无感。

排障时看响应头 `X-Ferry-Provider` / `X-Ferry-Model` / `X-Ferry-Route`
（`route=default strategy=cost-first target=auto chain=qwen/qwen-plus>deepseek/deepseek-chat`），
一眼能定位"走了哪条路由、为什么是这家"。

---

**相关文档**：[01 总体架构](01-architecture.md) ｜ [06 插件与配额](06-plugins-quota.md)

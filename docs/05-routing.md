# 05 · 路由与容灾

> [Ferry 文档](README.md) › 路由
>
> 上一篇：[04 流式代理](04-streaming.md) ｜ 下一篇：[06 插件与配额](06-plugins-quota.md)

实现在 `core/route/ModelRouter`，`decide(model, headers)` 近乎纯函数（只多读一份延迟统计），
所以选路逻辑可以完全脱网单测。配置结构对标阿里云 AI 网关的 Model API（[ADR-0007](adr/0007-model-api-config.md)）。

## 5.1 模型 API 与变体池

配置以**模型**为中心：客户端请求里写的 `model` 必须是 `models` 里声明的模型条目，
每个条目下挂一个变体池——同一个模型名可以由多个 provider 提供：

```yaml
providers:                      # 只管"怎么连"
  - name: qwen
    base-url: https://dashscope.aliyuncs.com/compatible-mode/v1

models:
  - name: qwen-plus             # 客户端调用的模型名
    strategy: weight
    fallback: [deepseek-chat]   # 变体池全失败后依次尝试的模型名，最多 3 跳
    variants:
      - provider: qwen          # 变体：provider + 上游模型名 + 权重
        weight: 100             # （model 省略则与 name 相同）
      - provider: private
        model: qwen2-72b-instruct
        weight: 30
```

语义模型名（`auto` 之类）不是特殊机制：它就是一个变体池随便配的普通模型条目。
**未声明的模型名回 404，不静默改路**——客户端写错模型名比 404 难查得多。

换供应商只改模型条目，业务代码不动——这是模型 API 的全部意义。

## 5.2 策略

`strategy` 决定变体的尝试顺序，第一个成功的变体就是这次请求的结果：

| 策略 | 算法 | 适用 |
|---|---|---|
| `weight`（默认） | 按变体权重加权随机出主选，其余按权重排（降级次序） | 多供应商分流 |
| `latency-first` | 首字节 EWMA 升序，无数据的排前面（让它先跑一次） | 交互场景 |
| `canary` | `x-ferry-user`（其次 `authorization`）hash 稳定分桶 | 新模型灰度 |
| `priority` | 配置顺序 | 主备关系 |

权重是**变体级**的：`weight: 30` 的变体拿 30% 的流量。价格 / cost-first 策略
留给 M3 计量一起做（价格是计量问题，主流程不引入）。

`latency-first` 的 EWMA α=0.2，约等于最近 5 次请求的加权平均——窗口太短会被抖动带偏，
太长对新变体不公平。

## 5.3 降级边界

**只有"尚未向客户端提交响应头"时才能降级。**

| 状态 | 可做的事 |
|---|---|
| 未提交响应头 | 换下一个变体、改状态码、返回错误体 |
| 已提交响应头、未写完 | 发 `data: {"error":...}` + `[DONE]`，断开 |
| 已写完 | 什么都不做 |

流式请求一旦开始输出内容，**禁止重试**——重试会让客户端收到两段拼接的答案。

降级链 = 策略排序的变体池 + `fallback` 里声明的模型名逐个解析出的变体（最多 3 跳，同候选去重）。
每个变体只试一次，全部失败回 502，`message` 带最后一个上游的错误。

## 5.4 熔断与健康检查（未实现）

设计上要做，M2 落地：

- 粒度 `provider + model`（变体），不按 provider 整体熔断（同一家不同模型可用性差异很大）；
- CLOSED →（错误率 > 50%，样本 > 20）→ OPEN，30s 后 HALF_OPEN，半开成功 3 次回 CLOSED；
- OPEN 期间该变体直接跳过，走 fallback；
- 状态本地维护，不跨节点同步——跨节点会引入新的共识问题，收益不抵成本；
- 主动健康检查用 `GET /models`（轻量、不烧 token），失败 3 次摘除。

现在没有这些，失败只靠"本次请求换下一个变体"，上一个请求的失败不会影响下一个请求的选择。

## 5.5 排障

响应头 `X-Ferry-Provider` / `X-Ferry-Model` / `X-Ferry-Route`
（`model=qwen-plus strategy=weight chain=qwen/qwen-plus>private/qwen2-72b-instruct>`），
一眼能定位"这个模型名有哪些变体、这次打了哪一家"。

---
**相关文档**：[01 总体架构](01-architecture.md) ｜ [06 插件与配额](06-plugins-quota.md) ｜ [ADR-0007](adr/0007-model-api-config.md)

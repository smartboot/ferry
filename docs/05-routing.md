# 05 · 路由与容灾

> [Ferry 文档](README.md) › 路由
>
> 上一篇：[04 流式代理](04-streaming.md) ｜ 下一篇：[06 插件与配额](06-plugins-quota.md)

## 5.1 模型别名

业务侧只认语义，不认厂商：

| 别名 | 策略 | 典型场景 |
|---|---|---|
| `auto` | cost-first | 默认 |
| `fast` | latency-first | 交互式对话 |
| `cheap` | 最低单价 | 批处理、离线任务 |
| `strong` | 指定旗舰模型 | 复杂推理 |
| 具体模型名 | 直连 | 灰度、调试 |

换供应商只改网关配置，业务代码不动——这是别名机制的全部意义。

## 5.2 策略

| 策略 | 算法 | 适用 |
|---|---|---|
| `weight` | 加权随机 | 多供应商分流 |
| `cost-first` | 单价 × 预估 token 排序 | 成本敏感 |
| `latency-first` | EWMA TTFT 排序 | 交互场景 |
| `canary` | header / user hash 分桶 | 新模型灰度 |
| `priority` | 配置顺序 + 失败顺延 | 主备关系 |

`latency-first` 的 EWMA 窗口建议 1~5 分钟：太短会被抖动带偏，太长对新模型不公平。

## 5.3 熔断

```
CLOSED ──(错误率 > 50%，样本 > 20)──▶ OPEN
   ▲                                   │
   │                             (30s 后)
   └──(半开成功 3 次)── HALF_OPEN ◀────┘
```

- 粒度：`provider + model`，不按 provider 整体熔断（同一家不同模型可用性差异很大）；
- OPEN 期间该组合直接跳过，走 fallback；
- 半开只放少量探测流量；
- 熔断状态按实例本地维护，不跨节点同步（跨节点会引入新的共识问题，收益不抵成本）。

## 5.4 降级边界

**只有"尚未向客户端提交响应头"时才能降级。**

| 状态 | 可做的事 |
|---|---|
| 未提交响应头 | 换上游、改状态码、返回错误体 |
| 已提交响应头、未写完 | 只能断开，或输出错误事件后结束 |
| 已写完 | 什么都不做 |

流式请求一旦开始输出内容，**禁止重试**——重试会导致客户端收到两段拼接的答案。

## 5.5 健康检查

- **被动**：滑动窗口错误率、超时率；
- **主动**：定时 `GET /models`（轻量、不烧 token），失败 3 次标记不可用；
- 不可用不等于熔断：健康检查失败直接摘除，熔断按 §5.3 恢复。

## 5.6 配置示例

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

排障时看响应头 `X-Ferry-Route`（`route=default strategy=cost-first target=auto chain=qwen/qwen-plus>deepseek/deepseek-chat`），
一眼能定位"走了哪条路由、为什么是这家"。

---

**相关文档**：[01 总体架构](01-architecture.md) ｜ [06 插件与配额](06-plugins-quota.md)

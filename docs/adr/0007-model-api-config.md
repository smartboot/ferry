# ADR-0007：配置结构以模型 API 为中心（对标阿里云 AI 网关）

- 状态：已接受
- 日期：2026-10
- 相关：[05 路由与容灾](../05-routing.md) ｜ [03 服务对接](../03-provider.md) ｜ [ADR-0001](0001-config-snapshot.md)

## 背景

M1 最初的配置是 provider 视角：provider 声明自己的模型清单 + 权重 + 价格，
`routes` 段再按 path / model / header 匹配把请求指到某个目标并附策略与降级链。
这带来三个问题：

1. "同一个模型名由多家提供"（换供应商不动业务代码的核心场景）要靠 routes 的
   model 改写间接表达，配置者需要同时理解 provider、route、strategy 三层才能拼出来；
2. 权重挂在 provider 上，但实际是"provider × 模型"的属性；
3. 语义别名（auto / fast / cheap / strong）是硬编码集合，语义由 routes 的 strategy 决定，
   名字与行为脱节。

## 决策

配置结构按**阿里云 AI 网关**的模型组织（服务 / Model API / 变体）：

- `services[]`（阿里云"创建服务"）只管"怎么连"：`protocol` / `base-url` / `api-key` / `timeout`；
- `model-apis[]`（阿里云 Model API）是客户端的调用入口：
  - **路由 URL** = `base-path` + 协议默认路由（openai → `{base-path}/v1/chat/completions` 等）；
    同一 `base-path + 路径`只能归属一个模型 API（路径唯一性）。路由在装配期注册进
    `ChatRoute` 的内部 Router（一个模型 API 一个 `ApiRoute` 子路由，`Router#match` 分发），
    数据面不做路径前缀匹配——配置变更时重新 build 一张路由表整表替换；
  - `models[]`：请求体 `model` 与条目名**精确匹配**；
  - `models[].providers[]` 是变体池：`service + model + weight`，`model` 省略 = 与条目同名
    （透传语义）。**一个模型名关联多个服务**，按权重分流、失败自动切换；
  - `fallback`：池子全挂后按序尝试（引用 `service + model`，最多 3 跳，可复用同一服务）；
  - `first-token-timeout`：首包超时（阿里云同款语义），超时走降级链；
- 语义模型名（auto 之类）是普通模型条目，不再有硬编码别名集合。

价格字段与 cost-first 策略**不引入**：价格是 M3 计量的一部分。
通配符匹配 / 按观测指标选优 / 智能路由（阿里云 by-model 通配 / by-metric / smart）
属 M2，不进配置。

## 后果

**好处**

- "一个模型名关联多个 provider"在配置里一眼可见，正是用户要表达的东西；
- base-path 让多个入口并存（统一入口 / 内网专用入口），路径唯一性在加载期校验；
- 别名机制被泛化消失：没有特殊路径，也没有"名字骗人"的坑；
- 未知模型名 404 的原则不变（按条目查表，查不到就是没配）。

**代价**

- `routes` 段被移除：path / header 匹配的灰度路由能力暂缺，
  记入 [06 插件与配额](../06-plugins-quota.md) 作 M2 设计；
- 按观测指标选优（原 latency-first）暂缺，`LatencyStats` 随之删除，M2 随 by-metric 回来；
- 变体级价格排序推迟到 M3 与计量一起做；
- 旧配置文件（providers / routes / models 段）启动失败——错误信息直接指路新结构。

## 替代方案

**保留 routes 叠加层**（模型定义变体池，routes 覆盖策略）：能力更全，
但多一层间接，M1 的排障成本与配置心智都翻倍。已放弃。

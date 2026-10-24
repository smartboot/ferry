# ADR-0007：配置结构以模型 API 为中心（对标阿里云 AI 网关）

- 状态：已接受
- 日期：2026-10
- 相关：[05 路由与容灾](../05-routing.md) ｜ [03 Provider](../03-provider.md) ｜ [ADR-0001](0001-config-snapshot.md)

## 背景

M1 的配置是 provider 视角：provider 声明自己的模型清单 + 权重 + 价格，
`routes` 段再按 path / model / header 匹配把请求指到某个目标并附策略与降级链。
这带来三个问题：

1. "同一个模型名由多家提供"（换供应商不动业务代码的核心场景）要靠 routes 的
   model 改写间接表达，配置者需要同时理解 provider、route、strategy 三层才能拼出来；
2. 权重、价格挂在 provider 上，但它们实际是"provider × 模型"的属性——
   同一家不同模型价格不同，权重也无法表达"这家只分 30% 流量给这个模型"；
3. 语义别名（auto / fast / cheap / strong）是硬编码集合，语义由 routes 的 strategy 决定，
   名字与行为脱节（叫 strong 却可能拿到最便宜的模型）。

## 决策

配置结构反转为**模型 API 视角**，对标阿里云 AI 网关的"Model API 绑定多个服务"：

- `providers[]` 只管"怎么连"（base-url / api-key / spec / timeout）；
- `models[]` 是客户端调用的模型名，每个条目下挂**变体池**：
  `variants: [{provider, model?, weight}]`，model 省略则与模型条目同名；
- `strategy` 与 `fallback`（引用模型名，最多 3 跳）配在模型条目上；
- 语义模型名（auto 之类）是普通模型条目，变体池随便配，不再有硬编码别名集合。

价格字段与 cost-first 策略**本期不引入**：价格是 M3 计量的一部分（估算 token 才有意义），
主流程先跑通 weight / latency-first / canary / priority 四种策略。

## 后果

**好处**

- "一个模型名关联多个 provider"在配置里一眼可见，正是用户要表达的东西；
- 权重天然是变体属性，weight/canary 的选路不再需要按 provider 去重修正；
- 别名机制被泛化消失：没有特殊路径，也没有"名字骗人"的坑；
- 未知模型名 404 的原则不变（按模型条目查表，查不到就是没配）。

**代价**

- `routes` 段被移除：path / header 匹配的灰度路由能力暂缺，
  记入 [06 插件与配额](../06-plugins-quota.md) 作 M2 设计；
- 变体级价格排序（cost-first）推迟到 M3 与计量一起做；
- 旧配置文件会启动失败——错误信息直接指路新结构（宁可不兼容，不可静默错配）。

## 替代方案

**保留 routes 叠加层**（模型定义变体池，routes 覆盖策略）：能力更全，
但多一层间接，M1 的排障成本与配置心智都翻倍。已放弃，header 灰度等 M2 再回来。

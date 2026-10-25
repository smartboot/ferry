# 10 · 待明确问题清单

> [Ferry 文档](README.md) › 待明确
>
> 上一篇：[09 路线图与风险](09-roadmap.md)

把"继续往下写就会卡住"的问题集中在这里。每条有编号、影响、选项和建议，状态为 `待决` / `已定` / `搁置`。

---

## 10.1 已定

### Q1 · Feat 的依赖版本与坐标（已定：本地 install + 版本属性）

`tech.smartboot.feat` 没有发布到 Maven 中央仓库，所以 `pom.xml` 用 `feat.version` 统一管理，
首次构建前在 feat 仓库（`2.4.3-SNAPSHOT`，即 `origin/master`）执行 `mvn -DskipTests install`。
**2.4.3 正式版发布后改回正式号**，其余不变。

数据面入口依赖的"控制器方法返回 `RouterHandler`"是 2.4.3 才有的能力，2.4.2 会把它当普通对象
做 JSON 序列化、静默错掉——这是最低版本线的来源。

### Q2 · 流式转发走哪条路（已定：透明 body 转发）

早期在"`onSSE` 拿 data 原样转发"和"`onResponseBody` 自己解字节"之间摇摆，中间一度统一到
`FeatAI.chatModel(...)` + `ChatModel#chatStream` 文本增量、网关重组 chunk（ADR-0006）。
当前结论（[ADR-0008](adr/0008-transparent-body-forwarding.md)）：协议同构下直接
`onResponseBody` 逐网络 chunk 原样转发，SSE 不切帧不重组，`usage` 与 `delta.tool_calls`
天然保留。`onSSE` 仍不用——它会把响应切帧成事件对象，透传要的是原始字节。

### Q4 · `/*` 返回 RouterHandler 是否可行（已定：可行，Feat 2.4.3）

三个验证点都有代码依据：

| 验证点 | 依据 |
|---|---|
| 控制器方法返回 `RouterHandler` | `ControllerSerializer` 生成 `router.route(url, methods, bean.xxx())`，返回值直接成为处理器 |
| `/*` 通配 | `NodePath` 的通配叶子（`TYPE_PATTERN_LEAF`）挂在 `patternPaths`，可匹配任意深度 |
| 匹配优先级 | `NodePath.match` 先查 `exactPaths`，未命中才遍历 `patternPaths` |

约束是"工厂方法无参 + 返回无状态单例"，落地细节见 [02 §2.2](02-server.md)。

### Q10 · `stream_options.include_usage` 要不要注入（已定：不注入）

透明转发不增删字段：客户端没写就不注入。usage 帧是否出现由客户端与上游约定；
要 usage 的客户端自己带 `stream_options`，网关原样搬运（此前"注入了也读不到"的
理由属于 ChatModel 路线，已随 [ADR-0008](adr/0008-transparent-body-forwarding.md) 作废）。

---

## 10.2 待决

### Q3 · 背压怎么落地

`04 §4.3` 曾经写"高水位暂停读上游"，但 feat-core 的 `HttpRest` **没有** `pause` / `resume`，
`HttpResponse` 也**没有** `isWritable`——这条现在写不出来，文档已改回"未实现"。

选项：

- A. 只做"水位 → 断开 + 计数"，放弃暂停（最简单，M2 可行）；
- B. 网关侧缓冲 + 丢弃策略（语义变差，流式丢帧不可接受）；
- C. 给 Feat 提需求：`HttpRest` 增加暂停/恢复读。

**建议**：M2 选 A，同时把 C 登记为上游待办。

### Q5 · API Key 怎么存、怎么校验

选项：

- A. 无盐 `sha256(key)` + 前缀索引列（查询快；key 本身是高熵随机串，不需要加盐）；
- B. 每 Key 独立盐 + 全表扫描（安全但 O(n)，Key 上万时不可接受）；
- C. 无盐 hash + 前缀索引 + 定期轮换。

**建议**：A。

---

## 10.3 架构项：M2 前必须定

| # | 问题 | 影响 | 建议 | 状态 |
|---|---|---|---|---|
| Q6 | 租户模型：`tenant` 是 Key 的属性还是独立实体？一个 Key 能否跨租户？删租户时 Key 怎么处理？ | 鉴权、配额、缓存隔离、计费 | tenant 独立实体，Key 归属唯一 tenant，删租户级联禁用 Key | 待决 |
| Q7 | 用量口径：一条 usage record 有哪些字段？缓存命中算不算 token？中断怎么计？价格字段随 [ADR-0007](adr/0007-model-api-config.md) 暂未引入，M3 计量时随变体级 price 一起回来 | 账单准确性、成本报表 | price 配在变体上（provider × 模型）；record 增加 `source=provider/estimated/cache`、`status`、`tenant`、`key_id`、`route` | 待决 |
| Q8 | 端点支持矩阵：除 `chat/completions`、`completions`、`embeddings`、`models` 外，`rerank` / `audio` / `images` / `responses` 支不支持？多模态 content parts 透传吗？ | 接口契约、body 缓冲策略 | 先明确"只支持文本 chat"，多模态列为后续 | 待决 |
| Q9 | 流式错误怎么表达：已经开始写 SSE 后上游 500，是发 `data: {"error":...}` 再 `[DONE]`，还是直接断开？ | 客户端兼容性 | 已按"发 error 帧 + `[DONE]`"实现，待 SDK 兼容性验证后定稿 | 待决 |
| Q11 | Filter 与 `RouterHandler` 的关系：Filter 链在哪一层执行？`Exchange` 怎么从 `Context` 构造？流式时 `postHandle` 何时触发？ | 治理链实现 | Filter 只在 `Forwarder.handle` 之前执行；`Exchange` 包装请求 + 已解析 body；流式 `postHandle` 在 `[DONE]` 后 | 待决 |
| Q12 | 插件热加载：类加载器怎么隔离？插件依赖版本冲突怎么办？ | 插件生态 | M5 用 `URLClassLoader` 子加载器 + SPI；禁止插件自带 Feat 依赖 | 待决 |
| Q13 | 控制面持久化：Admin API 改完的配置存哪？重启会不会丢？ | 控制面可行性 | M4 前只做"改文件 + 热加载"，DB 化放到控制面阶段 | 待决 |
| Q14 | 多实例 + 单机配额：标准形态就是多实例，但分布式配额 M5 才做——中间这段时间配额不准 | 数据正确性 | 启动检测到多实例 + `quota.store=memory` 时打 WARN，文档明确"仅单实例准确" | 待决 |

---

## 10.4 收尾项：可以边做边定

| # | 问题 | 备注 |
|---|---|---|
| Q15 | 优雅停机：`shutdown-timeout` 与上游超时的关系没定义；draining 状态机未定义 | 该配置项已从示例配置移除，M1 不做停机排空；需要 `/healthz` 区分 ready / draining |
| Q16 | 审计与隐私：默认不记 prompt，但排障与内容安全需要原文；开关粒度按租户还是按 Key？ | 建议按租户 + 脱敏 |
| Q17 | 上游密钥的 KEK 轮换流程 | 支持双 KEK 并存解密 |
| Q18 | MCP 的调用方身份：哪个 agent 用了哪个 tool，怎么审计 | 复用 Key + session id |
| Q19 | 发布物：jar 命名、Docker 镜像、Helm / compose | M1 前定 jar 名即可 |
| Q20 | 测试策略：上游契约测试（录制回放）、mock 上游、压测基线 | 现有 `MockUpstream` 可复用 |

---

## 10.5 建议的决策顺序

1. **Q3（背压）+ Q5（Key）**——M2 的骨架；
2. **Q6（租户）+ Q7（计费）**——决定数据模型，越晚改越贵；
3. **Q8–Q14**——M2 前补齐；
4. **Q15–Q20**——边做边定，不阻塞开工。

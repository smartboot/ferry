# 10 · 待明确问题清单

> [Ferry 文档](README.md) › 待明确
>
> 上一篇：[09 路线图与风险](09-roadmap.md)

把"继续往下写就会卡住"的问题集中在这里。每条有编号、影响、选项和建议，状态为 `待决` / `已定` / `搁置`。

---

## 10.1 阻塞项：M1 开工前必须有答案

### Q1 · Feat 的依赖版本与坐标（已定：A）

**问题**：`tech.smartboot.feat` 没有发布到 Maven 中央仓库（`search.maven.org` 查询 0 条）；本机 `.m2` 里是 `1.4.1-SNAPSHOT`，而方案依赖的 `Provider`、`InterceptorFunction` 是 **2.x** 才有的；上游 `origin/master` 是 `2.4.2`，但本地没安装。

**为什么阻塞**：`pom.xml` 写不出来，代码无法编译，CI 无法跑。

**选项**

- A. 以 2.4.2 为基线，先把 feat 全量 `mvn install` 到本地/私服，Ferry 依赖正式版本号；
- B. Ferry 用 Maven 多模块聚合（把 feat 作为 submodule），开发期免安装，但发布时要拆；
- C. 暂时依赖 SNAPSHOT，接受"每次拉代码都要先装 feat"。

**决定**：**A**。`pom.xml` 用 `feat.version` 统一管理（当前 `2.4.3-SNAPSHOT`），发布物不依赖 SNAPSHOT。
落地方式：在 feat 仓库的 `origin/master` 上 `mvn install` 到本地 `.m2`，CI 与私服同样处理。

**版本基线更新（2026-10）**：数据面入口依赖的"控制器方法返回 `RouterHandler`"（见下方 Q4）
是 **2.4.3** 才有的能力，2.4.2 会把 `RouterHandler` 当普通对象做 JSON 序列化、静默错掉。
因此 `feat.version` 现为 `2.4.3-SNAPSHOT`（本地 `mvn install` 后可编译）；**2.4.3 正式版发布后改回正式号**，
A 方案本身不变。

---

### Q2 · 流式转发走 `onSSE` 还是自建解析（待决）

**问题**：文档里有两种写法——[02 §2.7](02-server.md) 和 [04 §4.2](04-streaming.md) 用 `HttpRest#onSSE` + `SseClient#onData`；[ADR-0003](adr/0003-streaming-fidelity.md) 的示例用 `onResponseBody(Stream)` 自己解字节。

**为什么阻塞**：决定 `provider` 包要写多少代码，也决定要不要给 Feat 提 `onChunk` PR。

**选项**

- A. 统一走 `onSSE`：Feat 负责切帧，我们拿 `event.getData()` 原样转发，再解析 usage/finish_reason；
- B. 统一走 `onResponseBody(Stream)`：字节级保真，自己解帧，代码量最大但最可控。

**建议**：A 为默认，B 作为"上游不是标准 SSE"时的兜底。选 A 之后 ADR-0003 的示例要改，并明确"保真"指的是 data 字段不被改写。

---

### Q3 · 背压怎么落地（待决）

**问题**：[04 §4.3](04-streaming.md) 写的是"高水位暂停读上游"，但 feat-core 的 `HttpRest` **没有** `pause` / `resume`，`HttpResponse` 也**没有** `isWritable`。这条现在写不出来。

**为什么阻塞**：背压策略直接决定"慢客户端会不会拖死网关"。

**选项**

- A. 只做"水位 → 断开 + 计数"，放弃暂停（最简单，M1 可行）；
- B. 网关侧缓冲 + 丢弃策略（语义变差，流式丢帧不可接受）；
- C. 给 Feat 提需求：`HttpRest` 增加暂停/恢复读。

**建议**：M1 选 A 并把 C 登记为上游待办；文档里删掉"暂停读上游"，别写做不到的事。

---

### Q4 · `/*` 返回 RouterHandler 是否可行（已定：可行，Feat 2.4.3）

**问题**：Feat 是否支持控制器方法返回 `RouterHandler`；`feat-cloud-aot` 是否支持 `/*` 通配；
`/*` 与精确路由的优先级如何。

**结论**：三项全部落地，三个验证点都有代码依据。

| 验证点 | 依据 |
|---|---|
| 控制器方法返回 `RouterHandler` | `ControllerSerializer` 新增 `RETURN_TYPE_ROUTER_HANDLER`，生成 `router.route(url, methods, bean.xxx())`，工厂方法返回值直接成为处理器 |
| `/*` 通配 | `NodePath` 的通配叶子节点（`TYPE_PATTERN_LEAF`）挂在 `patternPaths`，可匹配任意深度 |
| 匹配优先级 | `NodePath.match` 先查 `exactPaths`，未命中才遍历 `patternPaths`，精确路由优先 |

**对 Ferry 的约束**：工厂方法必须**无参**（带参编译期报错）；返回值必须是**无状态单例**（所有连接共享）。
数据面入口因此定为 `@RequestMapping("/*")` + 单例 `ChatRoute`，逐条 `router.route` 的兜底写法作废。

**遗留动作**：补一条集成测试，钉住"新增精确端点后 `/v1/models`、`/admin/*`、`/metrics` 不被 `/*` 接管"。

---

### Q5 · API Key 怎么存、怎么校验（待决）

**问题**：两处说法冲突——[08 §8.4](08-runtime.md) 写"sha256 前缀比对"，[conf/ferry.yaml](../conf/ferry.yaml) 写"SHA-256 + 盐存储"。加盐之后无法做前缀索引比对，只能整表逐条 hash，两者实现完全不同。

**为什么阻塞**：鉴权代码、Key 管理 API、批量 Key 的查询性能。

**选项**

- A. 无盐 `sha256(key)` + 前缀索引列（查询快，泄露彩虹表风险低，因为 key 本身是高熵随机串）；
- B. 每 Key 独立盐 + 全表扫描（安全但 O(n)，Key 上万时不可接受）；
- C. 无盐 hash + 前缀索引 + 定期轮换。

**建议**：A。API Key 是高熵随机串，不需要加盐；文档与配置统一切到 A。

---

## 10.2 架构项：M2 前必须定

| # | 问题 | 影响 | 建议 | 状态 |
|---|---|---|---|---|
| Q6 | 租户模型：`tenant` 是 Key 的属性还是独立实体？一个 Key 能否跨租户？删租户时 Key 怎么处理？ | 鉴权、配额、缓存隔离、计费 | tenant 独立实体，Key 归属唯一 tenant，删租户级联禁用 Key | 待决 |
| Q7 | 用量与计费口径：一条 usage record 有哪些字段？缓存命中算不算 token？499 中断怎么计？**price 现在挂在 provider 上，但同一 provider 不同模型单价不同** | 账单准确性、成本报表 | price 下沉到 model 级；record 增加 `source=provider/estimated/cache`、`status`、`tenant`、`key_id`、`route` | 待决 |
| Q8 | 端点支持矩阵：除 `chat/completions`、`completions`、`embeddings`、`models` 外，`rerank` / `audio` / `images` / `responses` 支不支持？多模态 content parts 透传吗？`max-body-size: 8MB` 对图片够吗？ | 接口契约、body 缓冲策略 | 先明确"只支持文本 chat + embedding"，多模态列为后续；body 上限按场景分端点配置 | 待决 |
| Q9 | 流式错误怎么表达：已经开始写 SSE 后上游 500，是发 `data: {"error":...}` 再 `[DONE]`，还是直接断开？ | 客户端兼容性 | 统一发 OpenAI 风格的 error 帧再 `[DONE]`，并计 502 | 待决 |
| Q10 | `stream_options.include_usage` 注入策略：客户端显式传 `false` 时，覆盖还是尊重？ | 计量精度 vs 契约 | 尊重客户端；拿不到 usage 时走估算并标 `estimated` | 待决 |
| Q11 | Filter 与 `RouterHandler` 的关系：Filter 链在哪一层执行？`Exchange` 怎么从 `Context` 构造？流式时 `postHandle` 何时触发？ | 治理链实现 | Filter 只在 `ChatRoute.handle` 内部执行；`Exchange` 包装 `Context` + 原始 body；流式 `postHandle` 在 `[DONE]` 后 | 待决 |
| Q12 | 插件热加载：类加载器怎么隔离？怎么卸载？插件依赖版本冲突怎么办？ | 插件生态 | M5 用 `URLClassLoader` 子加载器 + SPI；禁止插件自带 Feat 依赖 | 待决 |
| Q13 | 控制面持久化：Admin API 改完的配置存哪？重启会不会丢？DB schema 是什么？ | 控制面可行性 | M4 前只做"改文件 + 热加载"，Admin API 写回文件；DB 化放到控制面阶段 | 待决 |
| Q14 | 多实例 + 单机配额：标准形态就是多实例，但配额 M5 才分布式——中间这段时间配额不准，要不要启动时直接拒绝这个组合？ | 数据正确性 | 启动检测到多实例 + `quota.store=memory` 时打 WARN，文档明确"仅单实例准确" | 待决 |

---

## 10.3 收尾项：可以边做边定

| # | 问题 | 备注 |
|---|---|---|
| Q15 | 优雅停机：`shutdown-timeout` 与上游 `total` 超时的关系没定义；draining 状态机未定义。**该配置项已从示例配置移除**，M1 不做停机排空 | 需要 `/healthz` 区分 ready / draining |
| Q16 | 管理端口默认 `127.0.0.1`，Docker 又映射 `-p 18083` —— 容器内不可达 | 部署文档要明确覆盖方式 |
| Q17 | 审计与隐私：默认不记 prompt，但排障与内容安全需要原文；开关粒度按租户还是按 Key？ | 建议按租户 + 脱敏 |
| Q18 | 上游密钥的 KEK 轮换流程 | 支持双 KEK 并存解密 |
| Q19 | MCP 的调用方身份：哪个 agent 用了哪个 tool，怎么审计 | 复用 Key + session id |
| Q20 | 发布物：jar 命名、Docker 镜像、Helm / compose | M1 前定 jar 名即可 |
| Q21 | 测试策略：上游契约测试（录制回放）、mock 上游、压测基线 | demo 已有 mock/bench 可复用 |

---

## 10.4 建议的决策顺序

1. **Q1（依赖）**——不定它，什么都写不了；
2. **Q4（路由形态）+ Q2（流式路径）+ Q3（背压）**——决定数据面骨架；
3. **Q5（Key）+ Q6（租户）+ Q7（计费）**——决定数据模型，越晚改越贵；
4. **Q8–Q14**——M2 前补齐；
5. **Q15–Q21**——边做边定，不阻塞开工。

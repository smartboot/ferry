# 08 · 运行时

> [Ferry 文档](README.md) › 运行时
>
> 上一篇：[07 缓存与内容安全](07-cache-guard.md) ｜ 下一篇：[09 路线图与风险](09-roadmap.md)

配置、观测、部署、安全——上线之后才会痛的部分。**M1 只有配置这一段是真的在跑**，其余标了里程碑。

## 8.1 配置

### 快照模型

配置解析后构建**不可变快照** `FerryConfig`（ADR-0001 铁律：路由层与转发层只读）。
快照本身就是容器 Bean（`@Bean("config", order = 0)`）：路径从 feat.yaml 的 `ferry.config` 经
`@Value` 编译期烘入（默认 `conf/ferry.yaml`），运行期优先级为系统属性 `ferry.config`
> 环境变量 `FERRY_CONFIG` > 烘入值。装载在 `@PostConstruct`（order=0，先于数据面的
默认 order）完成；请求期真正被读的是由它派生的对象图——各 `ApiRoute`
持有的模型 API 配置、`Forwarder` 按 service 池化的连接。

热加载（M2）因此不走"换引用"：派生对象图不会跟着一个 `AtomicReference` 自动换代，
换掉引用只会静默失效。正确形态是显式重载——重新 `ConfigLoader.load`、校验通过后
拿新快照 rebuild Router（替换 `volatile router`）并重建 `Forwarder` 连接池，失败保留旧代
继续服务。M1 只在启动时加载一次。

### 生效字段（M1）

| 段 | 生效字段 |
|---|---|
| `services[]` | `name`、`protocol`、`base-url`、`api-key`、`timeout`、`max-concurrency` |
| `model-apis[]` | `name`、`protocol`、`base-path`、`api-keys`、`fallback`、`models`（`name`、`providers`：`service` / `model` / `weight`） |

监听参数（`port` / `host`）属于框架配置，在 `src/main/resources/feat.yaml` 的 `server` 段设置，
编译期由 feat-cloud-aot 烘进 `FeatApplication`。请求体大小上限固定 8MB（`ModelApiHandler#MAX_BODY_SIZE`），
等 feat.yaml 支持 long 类型字段后再做成可配。

`admin` / `plugins` / `observability` 这些规划段**当前不读取**，示例配置里也不放——
配了以为生效，是比缺功能更糟的事故。在 ferry.yaml 里写 `server`、旧 `routes`、旧 `providers`
或旧顶层 `models` 段都会**直接启动失败**并指路：静默忽略的后果是"改了以为生效"。

### 校验

- 全量校验后才返回快照，任一错误抛 `ConfigException`，进程 `exit 2`，不带着半份配置对外服务；
- 字段名写错直接失败：`providers[0] 存在未知字段: time-out（可用: [...]）`，
  不会静默退化成默认值（这类错在运行期只表现为"偶发超时"，几乎查不出来）。

## 8.2 可观测（M3）

| 指标 | 类型 | 标签 |
|---|---|---|
| `ferry_requests_total` | Counter | route / model / status |
| `ferry_tokens_total` | Counter | model / type / tenant |
| `ferry_request_duration_seconds` | Histogram | route / model |
| `ferry_ttft_seconds` | Histogram | model |
| `ferry_upstream_errors_total` | Counter | provider / reason |

追踪走 OpenTelemetry，遵循 `gen_ai.*` 语义约定，一个请求一个 span、上游调用一个子 span。

现在排障靠两个地方：响应头 `X-Ferry-Provider` / `X-Ferry-Model` / `X-Ferry-Route`，
以及 DEBUG 日志（每请求一条 `route xxx -> ...`，失败时一条上游错误）。

## 8.3 部署

| 形态 | 组件 | 适用 |
|---|---|---|
| 单机 | Ferry | POC、边缘、小规模 |
| 标准 | Ferry × N + Redis + LB | 生产主力（需分布式配额，M5） |
| 完整 | 标准 + Milvus + Prometheus + OTel | 大规模 |

**数据面永远无状态**：配置是内存快照，状态外置，实例可随时扩缩。

升级用双实例滚动：摘流量 → 等在途流式结束 → 停止 → 升级 → 回挂。
流式请求不能被优雅中断（M1 没有 draining 状态机），滚动窗口要按最长请求估算。

容量数字不在这里写：压测基线出来之前，任何 QPS 都是猜的。

## 8.4 安全（M2）

| 面 | 措施 |
|---|---|
| 入站鉴权 | API Key（sha256 前缀比对）、IP 白名单、模型白名单 |
| 上游密钥 | 环境变量注入，永不落日志；落库时 AES-GCM 加密（控制面阶段） |
| 管理面 | 默认只监听本机；独立 token |
| 传输 | TLS 由部署层终止，支持前置 mTLS |
| 审计 | 全量调用审计，含中断（499） |

M1 没有鉴权：网关假定部署在内网、由上游 Ingress 兜住访问控制。**不要把 M1 直接暴露到公网。**

## 8.5 信创与兼容

| 项 | 目标 |
|---|---|
| JDK | 8 / 11 / 17 / 21（源码与字节码都是 1.8） |
| CPU | x86_64、ARM64（鲲鹏 / 飞腾） |
| OS | 麒麟 V10、统信 UOS、openEuler |
| 数据库 | 达梦、人大金仓（仅控制面用，M5） |

原则：**核心功能不依赖任何非国产中间件**，Redis / MySQL 均为可选。

---

**相关文档**：[06 插件与配额](06-plugins-quota.md) ｜ [09 路线图与风险](09-roadmap.md)

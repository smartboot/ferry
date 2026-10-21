# 08 · 运行时

> [Ferry 文档](README.md) › 运行时
>
> 上一篇：[07 缓存与内容安全](07-cache-guard.md) ｜ 下一篇：[09 路线图与风险](09-roadmap.md)

配置、观测、部署、安全——上线之后才会痛的部分。

## 8.1 配置与热更新

### 快照模型

配置解析后构建**不可变快照** `ConfigSnapshot`，请求持有快照引用，热更新时原子替换引用，全程无锁：

```java
volatile ConfigSnapshot current;

void reload(ConfigSnapshot next) {
    ConfigSnapshot old = this.current;
    this.current = next;
    old.close();   // 引用计数归零后释放
}
```

为什么整份替换而不是增量命令，见 [ADR-0001](adr/0001-config-snapshot.md)。

### 来源优先级

`Admin API` > `配置中心（Nacos）` > `本地 YAML`。

### 校验与回滚

- 加载前全量 schema 校验，非法配置直接拒绝，**保留旧快照继续服务**；
- 保留最近 10 个版本，支持一键回滚；
- 变更审计：谁、何时、改了什么。

### 配置分段

| 段 | 内容 |
|---|---|
| `server` | 端口、监听地址、请求体上限 |
| `admin` | 管理面地址、账号 |
| `providers[]` | 上游地址、密钥、spec、单价 |
| `routes[]` | 匹配规则、策略、fallback |
| `plugins` | auth / quota / cache / guard / metrics / audit |
| `observability` | tracing、logging |

完整示例见仓库根目录 [conf/ferry.yaml](../conf/ferry.yaml)。

### 当前版本真正生效的字段（M1）

文档写在前面，实现只覆盖一部分；这里列出**实际会被读取**的字段，避免"配了以为生效"：

| 段 | 生效字段 |
|---|---|
| `server` | `port`、`host`、`max-body-size` |
| `providers[]` | `name`、`spec`、`base-url`、`api-key`、`models`、`weight`、`price.input`、`price.output`、`timeout`、`max-concurrency` |
| `routes[]` | `name`、`match.path`、`match.model`、`match.header`、`model`、`strategy`、`fallback` |

这三段内的**未知字段直接导致启动失败**：`time-out` 这类拼写不会退化成默认值，而是报出
`providers[0] 存在未知字段: time-out（可用: [...]）` 后 `exit 2`。配置错一项就是事故，
宁可起不来也不要带着可疑参数跑。

`admin` / `plugins` / `observability` 是 M2+ 的规划段，当前版本不读取、也不校验。

## 8.2 可观测

### 指标

| 指标 | 类型 | 标签 |
|---|---|---|
| `ferry_requests_total` | Counter | route / model / status |
| `ferry_tokens_total` | Counter | model / type / tenant |
| `ferry_request_duration_seconds` | Histogram | route / model |
| `ferry_ttft_seconds` | Histogram | model |
| `ferry_upstream_errors_total` | Counter | provider / reason |
| `ferry_cache_hits_total` | Counter | level |
| `ferry_quota_rejected_total` | Counter | tenant / dim |
| `ferry_stream_backpressure_drop_total` | Counter | — |

### 追踪

OpenTelemetry，遵循 `gen_ai.*` 语义约定（`gen_ai.system`、`gen_ai.request.model`、`gen_ai.usage.input_tokens`）。
一个请求一个 span，上游调用一个子 span；流式请求额外记录 TTFT 时间点。

### 日志

JSON 结构化，字段：`trace_id`、`tenant`、`key_id`、`model`、`tokens`、`cost`、`latency`、`status`。
默认不记录 prompt 正文；审计日志与运行日志分离。

## 8.3 部署与容量

### 形态

| 形态 | 组件 | 适用 |
|---|---|---|
| 单机 | Ferry | POC、边缘、小规模 |
| 标准 | Ferry × N + Redis + LB | 生产主力 |
| 完整 | 标准 + Milvus + Prometheus + OTel | 大规模 |

**数据面永远无状态**：配置是内存快照，状态外置，实例可随时扩缩。

### 容量参考

| 规格 | 非流式 QPS | 并发 SSE | 内存 |
|---|---|---|---|
| 2C4G | 3,000 | 1,000 | 512MB |
| 4C8G | 8,000 | 3,000 | 1GB |
| 8C16G | 15,000 | 6,000 | 2GB |

> 目标值，需 `ferry-bench` 实测校准，对外发布前不得引用。

### 升级

双实例滚动：摘流量 → 等在途流式结束（最长 `total` 超时）→ 停止 → 升级 → 回挂。
流式请求不能被优雅中断，滚动窗口要按最长请求估算。

## 8.4 安全

| 面 | 措施 |
|---|---|
| 入站鉴权 | API Key（sha256 前缀比对）、JWT、IP 白名单、模型白名单 |
| 上游密钥 | AES-GCM 加密存储，KEK 来自环境变量 / KMS，永不落日志 |
| 管理面 | 默认只监听本机；独立 token；`If-Match` 乐观锁 |
| 传输 | TLS 由部署层终止，支持前置 mTLS |
| 防重放 | 时间戳 + nonce（可选） |
| 审计 | 全量调用审计，含 499（中断） |
| 供应链 | 依赖漏洞扫描接入 CI |

## 8.5 信创与兼容

| 项 | 目标 |
|---|---|
| JDK | 8 / 11 / 17 / 21 |
| CPU | x86_64、ARM64（鲲鹏 / 飞腾） |
| OS | 麒麟 V10、统信 UOS、openEuler |
| 数据库 | 达梦、人大金仓（仅控制面用，M5） |

原则：**核心功能不依赖任何非国产中间件**，Redis / MySQL 均为可选。

---

**相关文档**：[06 插件与配额](06-plugins-quota.md) ｜ [09 路线图与风险](09-roadmap.md)

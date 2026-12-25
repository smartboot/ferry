# Ferry · 智渡

**把请求，渡到对的模型。**

Ferry 是面向 **Java 中台** 的 AI 网关，用于**统一收口企业所有业务的模型调用**。基于 [Feat](https://gitee.com/smartboot/feat) 构建，不依赖 Envoy、Istio 或 Kubernetes，目标交付形态是一个 JVM、一个可执行 JAR。

当前版本已交付：**OpenAI / Anthropic 双协议入口、模型路由、上游转发、JSON/SSE 响应回写、失败降级、Token 用量统计、访问日志、管理端点（用量 / 指标 / 状态 / 配置视图；热更新由数据面自动轮询）**。

[产品定义与路线图](docs/product/definition-and-roadmap.md) · [中台接入指南](docs/product/access-guide.md) · [架构文档](docs/architecture/)

[![Gitee star](https://gitee.com/smartboot/ferry/badge/star.svg?theme=dark)](https://gitee.com/smartboot/ferry/stargazers)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-8%2B-orange.svg)]()
[![Status](https://img.shields.io/badge/status-beta-orange.svg)]()

> **项目状态：beta（M2 已交付，M3 核心能力已交付）。** 数据面与治理面均有 HTTP/SSE 集成测试覆盖。配置格式与接口仍可能演进，接入前请锁定版本。

## 为什么是 Ferry

**核心场景**：中台统一收口各业务线的模型调用。业务侧只需把 `base_url` 指向 Ferry，由中台负责模型选择、上游切换与失败降级。

| | Ferry | Higress | LiteLLM |
|---|---|---|---|
| 技术栈 | **纯 Java**，与中台同栈 | Envoy / Istio / Wasm | Python |
| 部署形态 | **单进程、单 JAR** | 云原生组件较多 | 代理 + 常见外部依赖 |
| 扩展方式 | **直接写 Java** | Wasm 插件 | Python 扩展 |
| 适合谁 | **Java 中台团队**、政企私有化 | 已有 K8s / 云原生体系的团队 | Python / AI 应用团队 |

Ferry 不替代 Ingress 网关。它聚焦**模型调用这一层**；Kubernetes 入口仍可交给 Higress、NGINX 或 F5。

## 当前实现

- **服务端使用 [Feat Cloud](https://gitee.com/smartboot/feat)**：负责应用启动、Bean 装配和 HTTP 入口。
- **上游调用使用 Feat Core HttpClient**：透明转发优先保留请求 JSON 字段和 SSE 原始数据，不把 Ferry 的必经路径建立在 Feat AI ChatModel 的消息体映射上。
- **模型路由独立于 HTTP Handler**：RoutePlanner 将公开模型名解析为不可变的有序候选列表，Forwarder 直接执行候选列表。
- **协议适配独立于驱动**：客户端协议与上游协议是两个维度——同协议字节透传，跨协议（OpenAI ↔ Anthropic）做语义转换；工具调用等无法无损映射的语义明确报 400，不静默丢弃。
- **Provider Runtime 管理连接资源**：按配置初始化 HttpClient，共享异步 I/O 线程组由 ProviderRegistry 统一关闭；热更新换代时在途请求按引用计数安全排干。

## 能力优先级

按产品路线图推进，**先接入，再治理与可观测**：

1. **P0 接入能力**（已交付）：OpenAI / Anthropic 双协议入口、多上游接入、模型路由与 Fallback、消费者鉴权、JSON/SSE 透传
2. **P1 治理与可观测**（已交付）：Token 粗统计、访问日志、用量与指标端点
3. **P2 体验与扩展**（核心已交付）：配置热更新、管理控制台、Anthropic 协议；Provider Driver 扩展机制仍属后续

详见 [产品定义与路线图](docs/product/definition-and-roadmap.md)。中台接入请看 [接入指南](docs/product/access-guide.md)。

## 非目标

- 不提供模型推理服务本身；
- 不替代 K8s Ingress 或南北向流量网关；
- 不做复杂的多租户计费与充值体系（OneAPI 类中转站定位）；
- 不在核心转发链路中引入不必要的通用规则引擎。

## 架构

```
业务应用 / AI Agent
        │
        │ OpenAI-compatible / Anthropic Messages（HTTP + SSE）
        ▼
┌────────────────────────────┐
│ controller / API ingress   │  认证、端点检查、请求解析
└─────────────┬──────────────┘
              ▼
┌────────────────────────────┐
│ route                      │  RoutePlanner：模型 → 有序候选计划
└─────────────┬──────────────┘
              ▼
┌────────────────────────────┐
│ forward                    │  Forwarder：候选执行、重试、取消、响应回写
│        + protocol adapter   │  StreamRelay / MessageConverter（跨协议时）
└─────────────┬──────────────┘
              ▼
┌────────────────────────────┐
│ provider / runtime          │  ProviderRegistry、ProviderConnection
└─────────────┬──────────────┘
              ▼
    OpenAI-compatible / Anthropic 上游服务
    （云模型或自建推理服务）

旁路：metrics / admin（用量、状态、配置视图）
```

单 Maven 模块、单 JVM。API Protocol、Protocol Adapter、Provider Driver 和执行层有明确边界，但不会为了“插件化”提前把内部每个类都开放成 SPI。

## 能力与里程碑

| 能力 | 当前状态 |
|---|---|
| OpenAI 兼容入口 | `POST /v1/chat/completions`、`/v1/completions`、`/v1/embeddings`、`GET /v1/models` |
| Anthropic 入口 | `POST /v1/messages`、`GET /v1/models`（Anthropic 形状） |
| 上游协议 | OpenAI-compatible 与 Anthropic Messages；入口协议与上游协议任意组合 |
| 跨协议转换 | 文本消息 / system / max_tokens / stop / usage / 流式事件双向转换；工具调用与多模态明确 400 |
| 模型路由 | 公开模型名精确匹配、变体权重选择、显式 fallback；混合协议候选池可用 |
| 请求体 | 上限 8 MiB，超限返回 HTTP 413；支持 chunked 请求体 |
| 非流式响应 | 有界缓冲后回写，上限 16 MiB；上游 gzip 自动解压后以明文回写 |
| SSE | 原始事件透传（同协议）或逐事件转换（跨协议）；响应开始后不切换 Provider；截断按客户端协议补错误终态 |
| 失败降级 | 响应未开始时，网络异常及 408、429、5xx 切换下一候选；其他 4xx 不自动重试 |
| 消费者鉴权 | `api-keys` + `Authorization: Bearer`（两种协议入口统一） |
| Token 统计 | JSON usage 与 SSE usage 帧归集，按 api × model × service 与消费者 keyHash 维度 |
| 访问日志 | 每请求一行：状态、终态服务、尝试次数、延迟、首字延迟、字节数、token |
| 管理面 | `/admin/usage`、`/admin/status`、`/admin/config`、`/admin/logs`（最近请求）；管理员账户（`admin_users`，用户名 + 密码哈希）登录；服务令牌 `admin.api-keys` 为空时 Bearer 通道关闭（fail-closed） |
| 管理台 | React 单页管理台（供应商 / 模型 / Model API / API Key CRUD + 概览），`frontend/` 构建后打进 JAR，浏览器打开 `http://localhost:8080/` 即用；登录会话（`POST /login` 用户名 + 密码换 Cookie，未登录 401 退出到登录页） |
| 管理 REST API | `/api/v1/providers|models|model-apis|api-keys` CRUD + `/admin/*` 治理端点；鉴权：`/admin` 与 `/api/v1` 均 `Authorization: Bearer`（服务令牌）优先，未传回落登录会话（未授权 401） |
| 请求日志 | 最近请求明细（进程内 ring buffer，`GET /admin/logs`）：时间 / 入口 / 模型 / 上游 / keyHash / 状态 / 耗时 / token |
| 配置热更新 | 数据面每 30s 轮询配置源（DB 指纹 / ferry.yaml mtime）自动换代；本网关 CRUD 写完即时生效（连接池与路由表原子换代，在途请求不受影响）；多实例共享 DB 时下一轮自动收敛 |
| 密钥存储 | 消费者 key 仅存 SHA-256；供应商 key AES-256-GCM 加密（`FERRY_ENCRYPTION_KEY`，未配置时用内置开发密钥并告警） |
| 模型单价与成本估算 | 管理台维护上游模型每百万 token 单价（输入/输出/币种）；终态请求按 供应商 × 上游模型 × usage tokens 估算金额（首页总消费、最近请求成本列、`/admin/usage` 的 upstreams/estimatedCosts）；估算为旁路，未定价即跳过，改价即时生效 |

## 快速开始

环境要求：JDK 8+、Maven 3.6+。

当前依赖 Feat `2.4.3-SNAPSHOT`。首次构建需要先将 CI 使用的 Feat 源码版本安装到本地 Maven 仓库：

```bash
git clone https://github.com/smartboot/feat.git ../feat
cd ../feat
git checkout 559e06224771c2188738378424cae5955aa00d75
mvn -B -DskipTests install

cd ../ferry
# 管理台前端（可选——不构建则 JAR 只有 API 网关，无浏览器管理界面）
cd frontend && npm install && npm run build && cd ..
mvn clean package
java -jar target/ferry.jar
```

启动后浏览器打开 `http://localhost:8080/` 即为管理台（React 单页，哈希路由）；
首次启动会在 `admin_users` 表创建 `admin` 账户，随机初始密码打印在启动日志中。
用它登录（换取服务端会话 Cookie，浏览器不保存密码）后即可管理供应商 / 模型 / 入口 /
API Key，并可在「系统设置」修改密码、新增/停用/删除管理员；会话失效自动退出到登录页。

默认业务配置路径为 `conf/ferry.yaml`，监听地址和端口在 `src/main/resources/feat.yaml` 的 `server` 段配置。需要覆盖业务配置路径时，可使用系统属性或环境变量：

```bash
java -Dferry.config=/path/to/ferry.yaml -jar target/ferry.jar
# 或
FERRY_CONFIG=/path/to/ferry.yaml java -jar target/ferry.jar
```

发起请求（OpenAI 入口）：

```bash
curl http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer sk-ferry-demo-client" \
  -d '{
    "model": "qwen-plus",
    "messages": [{"role": "user", "content": "你好"}],
    "stream": true
  }'
```

Anthropic 入口（在 `model-apis` 里配 `protocol: anthropic`）：

```bash
curl http://localhost:8080/ant/v1/messages \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer sk-ant-demo-0001" \
  -d '{
    "model": "claude-sonnet",
    "max_tokens": 1024,
    "messages": [{"role": "user", "content": "你好"}]
  }'
```

示例请求中的 `api-keys` 必须配置在对应的 `model-apis` 入口中。未配置 `api-keys` 时，入口不校验消费者 API Key。

更完整的中台接入步骤与检查清单见 [接入指南](docs/product/access-guide.md)。

## 运行状态检查

- `GET /healthz`：进程存活检查，不依赖上游服务。
- `GET /readyz`：就绪检查，确认配置中的 Provider 连接客户端已初始化；不主动探测供应商 API。
- 两个端点只接受 GET，其他方法返回 405。

## 管理面

管理员账户存于 `admin_users` 表（用户名 + PBKDF2 密码哈希）：首次启动表为空时自动创建
`admin` 账户，随机初始密码打印到启动日志；登录后可在「系统设置」修改密码、新增/停用/
删除管理员。`ferry.admin.api-keys` 是服务令牌（脚本/纳管调用的 Bearer 凭证），为空时
仅关闭 Bearer 通道（fail-closed），不影响账户登录。两个接口面与鉴权语义：

- **`/admin/*`（治理面）**：未带 `Authorization` 时认登录会话（`POST /login` 用用户名 +
  密码换取 `FEAT_SESSION` Cookie，空闲超时 feat.yaml `server.session.timeout`，默认
  30 分钟；账户停用/删除/改密后旧会话自动失效）；带 `Authorization: Bearer <服务令牌>`
  时按服务令牌放行（纳管探活与脚本走这条通道）。
- **`/api/v1/*`（控制面资源接口）**：优先看 `Authorization: Bearer <服务令牌>`
  （服务间调用/脚本），未传该头时回落登录会话（浏览器管理台）。

**`/api/v1` 资源接口**：

| 端点 | 说明 |
|---|---|
| `GET/POST /api/v1/providers`、`PUT/DELETE /api/v1/providers/{id}`、`enable`/`disable` | 供应商 CRUD（查询串带 `gatewayId` 时整请求转发到被纳管网关） |
| `/api/v1/models`、`/api/v1/model-prices` | 模型目录与单价区间 CRUD |
| `/api/v1/model-apis` | 入口路由 CRUD（整体提交） |
| `/api/v1/api-keys`（含 grants/batch 族） | 消费者密钥与授权关系 |
| `GET /api/v1/metrics` | Prometheus 文本格式（Bearer 抓取） |

**`/admin/*`（仅登录会话）**：

| 端点 | 说明 |
|---|---|
| `GET /admin/status` | 运行状态（纳管探活消费，探活方先远程登录换会话） |
| `GET /admin/usage`、`/admin/config`、`/admin/logs` | 管理台页面数据 |
| `GET/POST /admin/gateway-instances`（+`/{id}`、`probe`、`reload`） | 网关实例纳管登记 |
| `GET /healthz`、`GET /readyz` | 健康检查（无鉴权） |
| `POST /login`、`POST /logout` | 会话生命周期 |

```bash
# 登录换会话 Cookie（/admin 全部端点只认会话）
curl -c cookies.txt -X POST -H 'Content-Type: application/json' \
  -d '{"key": "sk-ferry-admin-0001"}' http://localhost:8080/login
# 用量（凭 Cookie）
curl -b cookies.txt http://localhost:8080/admin/usage
# 改 conf/ferry.yaml 后自动热更新（≤30s 轮询 mtime，无需任何调用）
# /api/v1 资源接口可用 Bearer（优先看 Authorization）
curl -H "Authorization: Bearer sk-ferry-admin-0001" http://localhost:8080/api/v1/providers
```

## 容器运行

先按“快速开始”完成 Maven 构建，再在项目根目录构建运行镜像：

```bash
docker build -t smartboot/ferry:0.1.0 .
docker run --rm -p 8080:8080 \
  -e FERRY_CONFIG=/etc/ferry/ferry.yaml \
  -v "$PWD/conf/ferry.yaml:/etc/ferry/ferry.yaml:ro" \
  smartboot/ferry:0.1.0
```

容器只包含运行时 JAR；业务配置从宿主机只读挂载。请先替换配置中的上游 API Key 和消费者演示 Key，不要把真实密钥提交到 Git。

## 配置示例

监听地址属于 Feat 框架配置；Ferry 业务配置包含上游服务、模型 API 入口与管理面。

```yaml
services:
  - name: qwen
    protocol: openai
    base-url: https://dashscope.aliyuncs.com/compatible-mode/v1
    api-key: REPLACE_WITH_QWEN_API_KEY
    timeout: 60s
    max-concurrency: 500

  - name: claude
    protocol: anthropic
    base-url: https://api.anthropic.com
    api-key: REPLACE_WITH_ANTHROPIC_API_KEY

model-apis:
  - name: chat
    protocol: openai
    base-path: /
    api-keys:
      - sk-demo-client
    models:
      - name: qwen-plus
        providers:
          - service: qwen
            weight: 100
    fallback:
      - service: deepseek
        model: deepseek-chat

  - name: ant
    protocol: anthropic
    base-path: /ant
    api-keys:
      - sk-ant-demo-0001
    models:
      - name: claude-sonnet
        providers:
          - service: claude
            model: claude-sonnet-4

admin:
  api-keys:
    - sk-ferry-admin-0001    # 未配置则管理面整体关闭
```

- `services` 描述上游连接：协议、地址、凭证、超时和最大并发连接数。
- `model-apis` 描述客户端入口：`base-path`、入口协议、消费者 API Key、公开模型名及其 Provider 变体。
- `providers[].model` 是发给上游的真实模型名；省略时使用公开模型名。
- `fallback` 按配置顺序追加到候选链末尾，并对重复 Provider/模型组合去重。
- 入口协议与上游协议任意组合：同协议透传，跨协议转换。

完整配置见 [conf/ferry.yaml](conf/ferry.yaml)。字段与引用在启动时由 ConfigLoader 校验；未知字段或无效配置会导致启动失败。

## 代码结构

```
ferry/
├── pom.xml
├── docs/
│   ├── product/             # 产品定义、路线图、接入指南
│   └── architecture/       # 架构基线、请求生命周期和源码映射
├── src/main/java/tech/smartboot/ferry/
│   ├── Ferry.java            # 启动入口
│   ├── controller/           # Web 层，按平面分包
│   │   ├── dataplane/        # 数据面（DataPlaneController）：通配入口、路由表装配、鉴权/预检/读体、模型选路、上游转发（重试切换/流式与缓冲中继/响应回写/终态记账/取消）
│   │   ├── api/              # 控制面开放接口（/api/v1：五类资源 CRUD、metrics）+ 鉴权/网关转发拦截器
│   │   ├── admin/            # 治理面端点（/admin：观测、网关实例纳管）+ 会话守卫拦截器
│   │   └── AuthController    # 跨平面的登录会话端点（login/logout）
│   ├── service/              # UpstreamService：按 provider 名称解析当前生效的上游配置与连接
│   ├── upstream/             # UpstreamClient、UpstreamClientManager（Feat HttpClient 实例映射与生命周期）
│   ├── config/               # 配置快照模型与 YAML 加载校验
│   ├── admin/                # 实例探活与纳管转发（GatewayProber）
│   ├── metrics/              # UsageMetrics（用量与延迟统计）、ModelPrices（单价快照）
│   ├── security/             # KeyHasher（审计指纹）、Crypto（密钥加解密）、AdminAuth（管理密钥比对）
│   ├── protocol/             # 协议常量、接线表（Wire）、Responder（协议响应写出）
│   ├── protocol/adapter/     # 跨协议转换（MessageConverter、StreamRelay）
│   ├── provider/             # ProviderConnection、ProviderRegistry
│   └── persistence/          # ConfigBridge（DB ↔ 快照）、entity/、mapper/
├── src/main/resources/feat.yaml
├── conf/ferry.yaml           # 业务配置示例
├── Dockerfile
└── docker-compose.yml
```

项目保持单 Maven 模块，按功能 package 组织代码。配置解析和路由候选可以独立测试；网络 I/O 与 Provider 连接生命周期由 Provider Runtime 管理。

## 参与贡献

- 提交 Issue：<https://gitee.com/smartboot/ferry/issues>
- 提交 PR 前请先开 Issue 对齐设计，避免大改返工。

## License

Ferry 遵循 **Apache-2.0** 协议开源，与 [Feat](https://gitee.com/smartboot/feat) 保持一致。

---

**Ferry · 智渡** —— 把请求，渡到对的模型。

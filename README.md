# Ferry · 智渡

**把请求，渡到对的模型。**

Ferry 是面向 **Java 中台** 的 AI 网关，用于**统一收口企业所有业务的模型调用**。基于 [Feat](https://gitee.com/smartboot/feat) 构建，不依赖 Envoy、Istio 或 Kubernetes，目标交付形态是一个 JVM、一个可执行 JAR。

当前版本聚焦最小可用接入闭环：**OpenAI 兼容请求接入、模型路由、上游转发、JSON/SSE 响应回写和失败降级**，并提供健康检查、就绪检查与容器运行示例。配额、计量、可观测、控制台及更多协议属于后续阶段，不作为当前已交付能力宣传。

[产品定义与路线图](docs/product/definition-and-roadmap.md) · [中台接入指南](docs/product/access-guide.md) · [架构文档](docs/architecture/)

[![Gitee star](https://gitee.com/smartboot/ferry/badge/star.svg?theme=dark)](https://gitee.com/smartboot/ferry/stargazers)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-8%2B-orange.svg)]()
[![Status](https://img.shields.io/badge/status-early--stage-red.svg)]()

> **项目状态：早期开发（M1 → M1.5）。** 当前最小数据面已具备 Java 8 CI 构建和 HTTP/SSE 集成测试，正在打磨接入能力（异常降级、断连取消、接入文档）。配置格式与接口仍可能演进，暂不建议作为生产环境的稳定 1.0 版本使用。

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
- **模型路由独立于 HTTP Handler**：ModelRouter 将公开模型名解析为不可变的有序候选列表，Forwarder 直接执行候选列表。
- **Provider Runtime 管理连接资源**：按配置初始化 HttpClient，共享异步 I/O 线程组由 ProviderRegistry 统一关闭。

## 能力优先级

按产品路线图推进，**先接入，再治理与可观测**：

1. **P0 接入能力**（当前主线）：OpenAI 兼容入口、多上游接入、模型路由与 Fallback、消费者鉴权、JSON/SSE 透传
2. **P1 治理与可观测**：Token 粗统计、基础限流/配额、请求日志与关键指标
3. **P2 体验与扩展**：配置热更新、简单管理能力、更多协议、Provider Driver 扩展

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
        │ OpenAI-compatible HTTP / SSE
        ▼
┌────────────────────────────┐
│ controller / API ingress   │  认证、端点检查、请求解析
└─────────────┬──────────────────┘
               ▼
┌────────────────────────────┐
│ core / route                │  ModelRouter、RouteStrategy
└─────────────┬──────────────────┘
               ▼
┌────────────────────────────┐
│ controller / execution     │  Forwarder、重试、取消、响应回写
└─────────────┬──────────────────┘
               ▼
┌────────────────────────────┐
│ provider / runtime          │  ProviderRegistry、Feat Core HttpClient
└─────────────┬──────────────────┘
               ▼
    OpenAI-compatible 上游服务
    （云模型或自建推理服务）
```

M1 先保持单 Maven 模块、单 JVM。API Protocol、Provider Driver 和执行层有明确边界，但不会为了“插件化”提前把内部每个类都开放成 SPI。

## 能力与里程碑

| 能力 | 当前状态 |
|---|---|
| OpenAI 兼容入口 | 已支持 `POST /v1/chat/completions`、`GET /v1/models` |
| 预留端点 | `/v1/completions`、`/v1/embeddings` 当前返回 501 |
| Provider 协议 | 当前仅支持 OpenAI-compatible 上游 |
| 模型路由 | 公开模型名精确匹配、变体权重选择（至少一个正权重候选）、显式 fallback |
| 请求体 | 上限 8 MiB，超限返回 HTTP 413 |
| 非流式响应 | 有界缓冲后回写，当前上限 16 MiB |
| SSE | 原始响应 chunk 透传；响应开始后不切换 Provider |
| 失败降级 | 下游响应尚未开始时，网络异常及 408、429、5xx 可尝试下一个候选；其他 4xx 不自动重试 |
| 消费者鉴权 | 配置 `api-keys` 后校验 `Authorization: Bearer <key>`；省略或空列表表示不启用。默认示例入口已启用演示 Key |
| 配额、计量、观测 | 尚未实现 |
| Anthropic / Gemini 等协议 | 后续阶段 |

集成测试已覆盖 JSON/SSE 转发、500/429 fallback、候选耗尽、SSE 断连取消、鉴权与 413 等路径。测试通过不等于生产级稳定性验收，Registry 关闭时在途请求等场景仍需继续补齐。

## 快速开始

环境要求：JDK 8+、Maven 3.6+。

当前依赖 Feat `2.4.3-SNAPSHOT`。首次构建需要先将 CI 使用的 Feat 源码版本安装到本地 Maven 仓库：

```bash
git clone https://github.com/smartboot/feat.git ../feat
cd ../feat
git checkout 559e06224771c2188738378424cae5955aa00d75
mvn -B -DskipTests install

cd ../ferry
mvn clean test package
java -jar target/ferry.jar
```

默认业务配置路径为 `conf/ferry.yaml`，监听地址和端口在 `src/main/resources/feat.yaml` 的 `server` 段配置。需要覆盖业务配置路径时，可使用系统属性或环境变量：

```bash
java -Dferry.config=/path/to/ferry.yaml -jar target/ferry.jar
# 或
FERRY_CONFIG=/path/to/ferry.yaml java -jar target/ferry.jar
```

发起请求：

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

示例请求中的 `api-keys` 必须配置在对应的 `model-apis` 入口中。未配置 `api-keys` 时，入口不校验消费者 API Key。

更完整的中台接入步骤与检查清单见 [接入指南](docs/product/access-guide.md)。

## 运行状态检查

- `GET /healthz`：进程存活检查，不依赖上游服务。
- `GET /readyz`：就绪检查，确认配置中的 Provider 连接客户端已初始化；不主动探测供应商 API。
- 两个端点只接受 GET，其他方法返回 405。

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

监听地址属于 Feat 框架配置；Ferry 业务配置只包含上游服务和模型 API 入口。

```yaml
services:
  - name: qwen
    protocol: openai
    base-url: https://dashscope.aliyuncs.com/compatible-mode/v1
    api-key: REPLACE_WITH_QWEN_API_KEY
    timeout: 60s
    max-concurrency: 500

  - name: deepseek
    protocol: openai
    base-url: https://api.deepseek.com/v1
    api-key: REPLACE_WITH_DEEPSEEK_API_KEY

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
          - service: deepseek
            model: deepseek-chat
            weight: 30
    fallback:
      - service: deepseek
        model: deepseek-chat
```

- `services` 描述上游连接：地址、凭证、超时和最大并发连接数。
- `model-apis` 描述客户端入口：`base-path`、消费者 API Key、公开模型名及其 Provider 变体。
- `providers[].model` 是发给上游的真实模型名；省略时使用公开模型名。
- `fallback` 按配置顺序追加到候选链末尾，并对重复 Provider/模型组合去重。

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
│   ├── controller/           # HTTP 入口与 Forwarder 执行层
│   ├── core/config/          # 配置模型与 YAML 加载校验
│   ├── core/route/           # ModelRouter
│   └── provider/             # ProviderConnection、ProviderRegistry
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

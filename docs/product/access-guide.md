# Ferry 中台接入指南

> 适用范围：M2 / M3 数据面与治理面  
> 目标读者：中台研发、负责把业务模型调用收口到 Ferry 的同学

---

## 1. 你会得到什么

把各业务线的 `base_url` 指向 Ferry 后：

- 业务使用 OpenAI 兼容 SDK 或 Anthropic SDK 调用（两种入口协议任意选）
- 中台统一决定模型走哪个上游（云模型或私有 vLLM），入口协议与上游协议**任意组合**
- 主上游 408 / 429 / 5xx 时自动切换候选；混合协议候选池可用
- 消费者用 API Key 访问入口（可选），审计维度只留 key 哈希
- Token 用量与延迟统计、每请求一行访问日志
- 管理端点：用量 / Prometheus 指标 / 状态 / 配置视图 / 热更新

Ferry **不** 替代 Ingress / Higress；它只做模型调用层。

---

## 2. 最短路径（本地验证）

### 2.1 构建

```bash
# 首次需要先安装 Feat（与 CI 固定提交一致）
git clone https://github.com/smartboot/feat.git ../feat
cd ../feat
git checkout 559e06224771c2188738378424cae5955aa00d75
mvn -B -DskipTests install

cd ../ferry
mvn clean test package
```

### 2.2 配置上游

编辑 `conf/ferry.yaml`：

1. 在 `services` 填入真实上游：`protocol`（openai / anthropic）、`base-url`、`api-key`
2. 在 `model-apis[]` 声明入口：`protocol`（客户端用哪套 SDK）、`base-path`、`api-keys`
3. 在 `models` 声明业务可见的公开模型名，用 `providers` 映射到上游服务（可多变体 + 权重）
4. 可选 `fallback` 作为全部变体失败后的托底
5. 可选 `admin.api-keys` 打开管理面

示例（精简）：

```yaml
services:
  - name: qwen
    protocol: openai
    base-url: https://dashscope.aliyuncs.com/compatible-mode/v1
    api-key: REPLACE_WITH_QWEN_API_KEY
    timeout: 60s

  - name: claude
    protocol: anthropic
    base-url: https://api.anthropic.com      # anthropic 写根地址
    api-key: REPLACE_WITH_ANTHROPIC_API_KEY

model-apis:
  - name: chat
    protocol: openai
    base-path: /
    api-keys:
      - sk-your-business-key
    models:
      - name: qwen-plus
        providers:
          - service: qwen
            weight: 100

  - name: ant
    protocol: anthropic
    base-path: /ant
    api-keys:
      - sk-your-ant-key
    models:
      - name: claude-sonnet
        providers:
          - service: claude
            model: claude-sonnet-4

admin:
  api-keys:
    - sk-your-admin-key
```

### 2.3 启动

```bash
java -jar target/ferry.jar
```

启动日志会打印 services 与 model-apis 路由表。配置错误会**直接导致启动失败**，不会带着坏配置对外服务。

### 2.4 验证

```bash
curl -s http://localhost:8080/healthz
curl -s http://localhost:8080/readyz

# OpenAI 入口
curl http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer sk-your-business-key" \
  -d '{
    "model": "qwen-plus",
    "messages": [{"role": "user", "content": "你好"}],
    "stream": false
  }'

# Anthropic 入口
curl http://localhost:8080/ant/v1/messages \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer sk-your-ant-key" \
  -d '{
    "model": "claude-sonnet",
    "max_tokens": 1024,
    "messages": [{"role": "user", "content": "你好"}]
  }'
```

OpenAI 客户端把 `base_url` 改为 `http://<ferry-host>:8080/v1`（或你配置的 base-path）即可。Anthropic SDK 通过自定义头传网关 Key：

```python
import anthropic
client = anthropic.Anthropic(
    base_url="http://ferry-host:8080/ant",
    auth_token="sk-your-ant-key",              # 网关鉴权走 Authorization: Bearer
    default_headers={"anthropic-version": "2023-06-01"},
)
```

---

## 3. 路由规则（必读）

1. 请求体里的 `model` 与 `model-apis[].models[].name` **精确匹配**
2. 命中后，按 `providers` 权重选主选与降级序
3. `providers[].model` 省略时，上游使用公开模型名；填写则改写为上游真实模型名
4. `fallback` 按配置顺序追加到候选链末尾，并去重
5. 下游响应**尚未开始**时，网络异常与 408 / 429 / 5xx 会尝试下一个候选；响应已开始（尤其是 SSE）后**不再切换**
6. **入口协议与上游协议不必相同**：同协议走字节透传；跨协议网关做语义转换。转换范围：文本消息、system、max_tokens、temperature、top_p、stop 序列、usage、流式事件。**工具调用、多模态内容块、结构化输出明确返回 400**（不会静默丢弃）；混合候选池里同协议的候选会正常接住这类请求。

---

## 4. 鉴权与审计

- `model-apis[].api-keys` 非空：请求必须带 `Authorization: Bearer <key>`（两种协议入口统一）
- 空列表或省略：该入口不校验消费者 Key
- Key 比较为常量时间；错误日志只暴露前 4 位
- 用量统计的消费者维度只记 **sha256 前 8 位哈希**——审计能区分"哪把 key"，拿不回原文

---

## 5. 端点与状态

| 路径 | 说明 |
|------|------|
| `POST {base-path}/v1/chat/completions` | OpenAI 入口主路径 |
| `POST {base-path}/v1/completions` | 文本补全 |
| `POST {base-path}/v1/embeddings` | 向量 |
| `GET  {base-path}/v1/models` | 该入口公开模型列表（按入口协议返回形状） |
| `POST {base-path}/v1/messages` | Anthropic 入口 |
| `GET /healthz` | 进程存活 |
| `GET /readyz` | Provider 连接已初始化 |
| 其他未注册路径 | 404 |

常见状态码：

| 码 | 含义 |
|----|------|
| 400 | 空 body / 非 JSON / 缺少 `model` / 请求无法跨协议转换（tools 等明确报错） |
| 401 | API Key 无效 |
| 404 | 模型名未配置，或路径未注册 |
| 413 | 请求体超 8 MiB |
| 415 | Content-Type 非 JSON |
| 502 | 候选耗尽或无法建立上游请求（网络层失败） |
| 503 | 网关未就绪、正在关闭，或 Registry 已 close |

末候选若返回上游业务错误体（如 500 JSON），网关会**透传**该状态与正文（跨协议时错误结构也会转换），便于排查。

---

## 6. SSE 与断连

- `stream: true`：同协议原始 chunk 透传；跨协议逐事件转换（OpenAI chunk ↔ Anthropic 事件）
- 终态检测按协议：OpenAI 检测 `data: [DONE]`，Anthropic 检测 `event: message_stop`；缺少时按**客户端协议**补一帧明确错误终态
- 客户端断连会取消当前上游请求，避免无人消费的继续生成

---

## 7. 管理面

配置 `admin.api-keys` 后启用；**未配置时无法登录，管理面请求一律 401**（fail-closed）。
接口分两个面（在线契约 `GET /openapi.json`，Bearer 或会话均可获取）：

- **公开 OpenAPI 面**（契约稳定，供脚本/Prometheus/其他管理台纳管）：五类资源
  `/api/v1/{providers,models,model-apis,api-keys,model-prices}`（查询串带 `gatewayId`
  时整请求转发到被纳管网关）、`/admin/status`（纳管探活）、`POST /admin/reload`（远程
  热更新）、`GET /admin/metrics`（Prometheus）、`/healthz`、`/readyz`。
- **管理台专属面**（浏览器专用，可随管理台演化，不进公开契约）：`/login`、`/logout`、
  `/admin/usage|config|logs`（页面数据）、`/admin/gateway-instances*`（实例纳管登记）。

鉴权两种形态（同一把管理密钥）：

- **浏览器管理台**：`POST /login`（body `{"key": "..."}`）换取服务端会话 Cookie
  （`FEAT_SESSION`，HttpOnly；空闲超时 feat.yaml `server.session.timeout`，默认 30
  分钟；进程重启后失效需重新登录）。密钥不再落浏览器 localStorage。管理台专属面
  **只认会话**（Bearer 不放行——泄漏的管理密钥换不到页面数据）。
- **脚本/服务间调用**：请求头 `Authorization: Bearer <管理密钥>`（仅公开面）。

| 端点 | 面 | 说明 |
|------|------|------|
| `POST /login` | 专属 | 管理密钥换会话 Cookie；密钥错误 401 |
| `POST /logout` | 专属 | 使当前会话失效 |
| `GET /admin/usage` | 专属 | 用量与延迟 JSON：api × model × service 维度（requests/success/failed/retries/upstreamFailures/tokens/延迟/字节），消费者 keyHash 维度 |
| `GET /admin/config` | 专属 | 当前生效配置（密钥一律掩码） |
| `GET /admin/logs?limit=` | 专属 | 最近请求明细（进程内 ring buffer，重启归零） |
| `GET/POST /admin/gateway-instances`（+`/{id}`、`probe`、`reload`） | 专属 | 网关实例纳管登记（DB 模式） |
| `GET /admin/status` | 公开 | ready / inFlight / uptime / 配置规模（纳管探活消费） |
| `POST /admin/reload` | 公开 | 热更新 `conf/ferry.yaml`：先校验后替换；失败返回 400 且**运行时不变**；成功后连接池与路由表原子换代，在途请求（含流式）持旧引用收尾 |
| `GET /admin/metrics` | 公开 | Prometheus 文本格式，可直接抓取 |
| `GET /openapi.json` | 公开 | 公开面 OpenAPI 3 在线规范 |

Token 统计口径：只在上游响应带 usage 时可得（JSON `usage` 字段或 SSE usage 帧）；`withUsage` 字段反映覆盖率。单进程内存计数，重启归零，不承诺精确计费。

---

## 8. 部署建议

- 单 JAR：`java -Dferry.config=/path/to/ferry.yaml -jar ferry.jar`
- 容器：只读挂载配置，不把真实 Key 打进镜像
- 监听地址在 `src/main/resources/feat.yaml` 的 `server` 段（改后需重新编译）
- 业务配置路径可用系统属性 / 环境变量覆盖，无需重编译
- 配置变更用 `POST /admin/reload`，不必重启进程

---

## 9. 接入检查清单

- [ ] `healthz` / `readyz` 正常
- [ ] 业务 Key 能调通，错误 Key 返 401
- [ ] 公开模型名与配置一致，错名返 404
- [ ] 非流式与 SSE 各验证一次
- [ ] （Anthropic 入口）`/v1/messages` 与 `/v1/models` 各验证一次
- [ ] （跨协议）带 tools 的请求确认 400 报错符合预期，或候选池里有同协议候选接住
- [ ] 故意让主 Provider 返 429/断开，确认 fallback 生效（若已配）
- [ ] `admin/usage` 能看到请求与 token 统计
- [ ] 改配置后 `POST /admin/reload`，验证新路由生效且在途请求不受影响
- [ ] 生产 Key 未提交到 Git

---

更多产品边界见 [definition-and-roadmap.md](definition-and-roadmap.md)；技术细节见 `docs/architecture/`。

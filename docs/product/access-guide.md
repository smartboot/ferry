# Ferry 中台接入指南

> 适用范围：M1 / M1.5 数据面  
> 目标读者：中台研发、负责把业务模型调用收口到 Ferry 的同学

---

## 1. 你会得到什么

把各业务线的 `base_url` 指向 Ferry 后：

- 业务仍使用 OpenAI 兼容 SDK / HTTP 调用
- 中台统一决定模型走哪个上游（云模型或私有 vLLM）
- 主上游 408 / 429 / 5xx 时可自动切换候选
- 消费者用 API Key 访问入口（可选）

Ferry **不** 替代 Ingress / Higress；它只做模型调用层。

---

## 2. 最短路径（本地验证）

### 2.1 构建

```bash
# 首次需要先安装 Feat（与 CI 固定提交一致）
git clone https://github.com/smartboot/feat.git ../feat
cd ../feat
git checkout 5b61e1390cd5c967562a850818e23c382e720bbf
mvn -B -DskipTests install

cd ../ferry
mvn clean test package
```

### 2.2 配置上游

编辑 `conf/ferry.yaml`：

1. 在 `services` 填入真实上游 `base-url` 与 `api-key`
2. 在 `model-apis[].models` 声明业务可见的公开模型名
3. 用 `providers` 把公开名映射到上游服务（可多变体 + 权重）
4. 可选 `fallback` 作为全部变体失败后的托底

示例（精简）：

```yaml
services:
  - name: qwen
    protocol: openai
    base-url: https://dashscope.aliyuncs.com/compatible-mode/v1
    api-key: REPLACE_WITH_QWEN_API_KEY
    timeout: 60s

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

curl http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer sk-your-business-key" \
  -d '{
    "model": "qwen-plus",
    "messages": [{"role": "user", "content": "你好"}],
    "stream": false
  }'
```

业务侧只需把 OpenAI 客户端的 `base_url` 改为 `http://<ferry-host>:8080/v1`（或你配置的 base-path）。

---

## 3. 路由规则（必读）

1. 请求体里的 `model` 与 `model-apis[].models[].name` **精确匹配**
2. 命中后，按 `providers` 权重选主选与降级序
3. `providers[].model` 省略时，上游使用公开模型名；填写则改写为上游真实模型名
4. `fallback` 按配置顺序追加到候选链末尾，并去重
5. 下游响应**尚未开始**时，网络异常与 408 / 429 / 5xx 会尝试下一个候选；响应已开始（尤其是 SSE）后**不再切换**

---

## 4. 鉴权

- `model-apis[].api-keys` 非空：请求必须带 `Authorization: Bearer <key>`
- 空列表或省略：该入口不校验消费者 Key
- Key 比较为常量时间；错误日志只暴露前 4 位

---

## 5. 端点与状态

| 路径 | 说明 |
|------|------|
| `POST {base-path}/v1/chat/completions` | 主路径，已实现 |
| `GET  {base-path}/v1/models` | 返回该入口公开模型列表 |
| `POST .../v1/completions` 等 | M1 返回 501 |
| `GET /healthz` | 进程存活 |
| `GET /readyz` | Provider 连接已初始化 |
| 其他未注册路径 | 404 |

常见状态码：

| 码 | 含义 |
|----|------|
| 400 | 空 body / 非 JSON / 缺少 `model` |
| 401 | API Key 无效 |
| 404 | 模型名未配置，或路径未注册 |
| 413 | 请求体超 8 MiB |
| 415 | Content-Type 非 JSON |
| 501 | 已规划但未实现的端点（completions / embeddings） |
| 502 | 候选耗尽或无法建立上游请求（网络层失败） |
| 503 | 网关未就绪、正在关闭，或 Registry 已 close |

末候选若返回上游业务错误体（如 500 JSON），网关会**透传**该状态与正文，便于排查。

---

## 6. SSE 与断连

- `stream: true` 时原始 chunk 透传，不解析业务事件
- 仅检测 OpenAI 风格 `data: [DONE]`；缺少时会向客户端补一帧明确错误终态
- 客户端断连会取消当前上游 `HttpRest`，避免无人消费的继续生成

---

## 7. 部署建议

- 单 JAR：`java -Dferry.config=/path/to/ferry.yaml -jar ferry.jar`
- 容器：只读挂载配置，不把真实 Key 打进镜像
- 监听地址在 `src/main/resources/feat.yaml` 的 `server` 段（改后需重新编译）
- 业务配置路径可用系统属性 / 环境变量覆盖，无需重编译

---

## 8. 接入检查清单

- [ ] `healthz` / `readyz` 正常
- [ ] 业务 Key 能调通，错误 Key 返 401
- [ ] 公开模型名与配置一致，错名返 404
- [ ] 非流式与 SSE 各验证一次
- [ ] 故意让主 Provider 返 429/断开，确认 fallback 生效（若已配）
- [ ] 生产 Key 未提交到 Git

---

更多产品边界见 [definition-and-roadmap.md](definition-and-roadmap.md)；技术细节见 `docs/architecture/`。

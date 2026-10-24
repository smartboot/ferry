# 04 · 流式代理

> [Ferry 文档](README.md) › 流式
>
> 上一篇：[03 Provider 对接](03-provider.md) ｜ 下一篇：[05 路由与容灾](05-routing.md)

流式是这类产品最容易翻车的地方：延迟敏感、生命周期长、状态多、还牵着钱。单独立一篇。

## 4.1 四条铁律

1. **零缓冲**：上游每个网络 chunk 立刻写下游并 flush；
2. **断连止损**：客户端断开 → 停止写回**并取消上游**（关掉上游连接，生成被打断）；
3. **未提交响应头才能降级**：一旦开始写 body，只能发错误事件或断开，不能改状态码；
4. **回调用候选序号隔离**：降级后旧上游的迟到回调必须丢弃。

## 4.2 零缓冲

任何"先收完再发"都会把首字延迟从 300ms 变成 8s。两端的分工：

| 位置 | API | 用法 |
|---|---|---|
| 上游 | `HttpRest#onResponseBody(Stream)` | feat-core 逐网络 chunk 回调原始字节（gzip 已透明解压），不切 SSE 帧 |
| 下游 | `HttpResponse#write` + `flush` | 每个 chunk 原样写回，不做任何重组 |

```java
rest.onResponseBody((resp, bytes, end) -> {
    if (bytes.length > 0) {
        ensureStreamCommitted(ctx, resp);   // 首个 chunk 时提交响应头
        writeRaw(ctx, bytes);               // 原样写回 + flush
    }
    if (end) {
        closeAndFinish(ctx);                // [DONE] 已随透传到达，收口
    }
});
```

禁止 gzip、禁止攒批、禁止等 `[DONE]` 再回。首次写之前先提交响应头（200 + 透传上游的
`Content-Type`），之后每个 chunk 只写 body 并 flush，不再改头。

## 4.3 背压（未实现）

现在没有背压：写失败 / 连接断开就停，不做水位控制。
feat-core 的 `HttpResponse` 没有 `isWritable`、`HttpRest` 没有 `pause`/`resume`，
"高水位暂停读上游"写不出来（[10 Q3](10-open-questions.md)）。

慢客户端拖死网关是典型事故，M2 必须补一条**无条件断开的硬上限**，不能只靠"暂停"。

## 4.4 断连止损

```java
@Override
public void onClose(HttpEndpoint endpoint) {
    proxy.onConnectionClosed(endpoint);   // 停止写回 + 关掉上游连接
}
```

断连即取消：`HttpRest#close()` 直接关掉上游连接，上游的生成被打断，费用不再照付。
ADR-0002 承诺的这条钩子此前只有分发链路、`ChatProxy` 没接（`inflight` 表只写不读），
改走 HttpClient 后一并接通。

注意 [02 §2.3](02-server.md) 的细节：**断开这条路径不要 `complete()` future**。

## 4.5 usage

| 情况 | 现状 |
|---|---|
| 非流式 / 流式 | **原样透传**：usage 帧随响应体直接到达客户端，网关不经手、不丢帧（`choices: []` 的帧也一样） |
| 网关侧计量 | 透传路径不解析 body；M3 计量时开旁路解析（见 [03 §3.6](03-provider.md) 边界清单） |

## 4.6 超时

三项生效：

| 项 | 取值 | 说明 |
|---|---|---|
| connect | `min(services[].timeout, 5s)` | 建连 |
| idle | `services[].timeout`（默认 60s） | 读空闲上限 |

`idle` 必须大于上游的最长静默时间，否则长回答会被网关自己掐断——这是配置事故的高发区，
推理类模型要把 `timeout` 放宽（示例里 deepseek 用 120s）。total 超时暂未实现。

## 4.7 保真

**现状：透明转发。** 上游发什么、客户端收什么：`id` / `delta.tool_calls` 增量 /
`finish_reason` / `usage` 全部是上游原值，网关不合成 chunk（唯一例外见 [03 §3.3](03-provider.md)：
上游流中途断掉时补一个错误事件 + `[DONE]` 收流）。

此前"网关重组 chunk + 等 feat-ai 提供 `onChunk` 回调"的路线（ADR-0003 / ADR-0006）
已被透明转发取代，见 [ADR-0008](adr/0008-transparent-body-forwarding.md)。

## 4.8 验收

| 项 | 标准 |
|---|---|
| 首字 | 单连接附加 TTFT < 15ms（同机 mock 口径） |
| 结束 | 客户端能收到 `finish_reason` 与 `[DONE]`；usage 帧原样到达 |
| 断开 | 断开后立即停止写回并取消上游（§4.4） |
| 计量 | usage 已到达客户端；网关侧计量 M3 |
| 内存 | 1000 并发流式，堆增长 < 50MB |

---

**相关文档**：[02 服务端](02-server.md) ｜ [05 路由与容灾](05-routing.md) ｜ [ADR-0008](adr/0008-transparent-body-forwarding.md)

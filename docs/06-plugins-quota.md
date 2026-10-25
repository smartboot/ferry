# 06 · 插件与配额

> [Ferry 文档](README.md) › 插件与配额
>
> 上一篇：[05 路由与容灾](05-routing.md) ｜ 下一篇：[07 缓存与内容安全](07-cache-guard.md)
>
> **状态：设计稿（M2+）。** 当前代码里没有 Filter 链，鉴权 / 配额 / 缓存 / 内容安全都还没接；
> 接进来的位置是 `Forwarder.handle` 之前。

## 6.1 两层扩展点

| 层 | 机制 | 场景 |
|---|---|---|
| 管理面 | Feat Cloud `InterceptorFunction` | 鉴权、CORS、访问日志 |
| 数据面 | Ferry `Filter` 链 | 配额、缓存、内容安全、改写 |

分开的原因：数据面 Filter 要参与流式生命周期（可能中断输出），而且要被外部插件扩展；管理面是纯请求-响应，用框架现成的就行。

## 6.2 Filter 契约

```java
public interface Filter {
    String name();

    /** 执行顺序，越小越先执行 */
    default int order() { return 100; }

    /** 返回 false 表示短路（已自行写响应） */
    CompletionStage<Boolean> filter(Exchange ex, FilterChain next);
}
```

`Exchange` 承载：原始请求、归一化后的 `ChatRequest`、命中的路由、租户/Key、计量器、插件间传递的 `attrs`。

规则：**插件之间不直接依赖**，只通过 `attrs` 通信；插件不得持有全局静态状态。

**Filter 必须非阻塞**：返回 `CompletionStage`，实现里不允许 `.get()`、同步 JDBC、同步 HTTP 客户端。
需要阻塞的能力（数据库配额、第三方审核 SDK）走 `FerryExecutors.blocking()` 专用池，
结果通过 `CompletableFuture` 回传；这类插件的耗时计入 `ferry_blocking_offload_seconds`，
持续偏高说明有插件在偷偷阻塞 I/O 线程（[ADR-0005](adr/0005-async-end-to-end.md)）。

## 6.3 执行顺序与失败策略

```
auth(10) → quota(20) → cache(30) → guard(40) → route(50) → audit(90)
```

| 插件 | 失败策略 | 理由 |
|---|---|---|
| auth | fail-close | 鉴权失败必须拒绝 |
| quota | fail-close（可配 fail-open） | 配额服务挂了是否放行，由部署方决定 |
| cache | fail-open | 缓存故障不该影响主链路 |
| guard | fail-close | 内容安全失败应拦截（可按策略放宽） |
| audit | fail-open | 审计异常只记录，不阻断 |

单个插件超时默认 1s，超时即视为失败。

## 6.4 加载方式

- 内置插件：`ServiceLoader` 自动发现；
- 外置插件：`plugins/` 目录 jar 热加载（M5），类加载器隔离，插件之间不可见；
- 插件只允许依赖 `core` 包与插件 SPI，禁止依赖 `server` 包（避免插件反过来绑死框架）。

## 6.5 配额：维度与指标

维度：`tenant` / `apiKey` / `model`，优先级 Key > 租户 > 全局。

| 指标 | 说明 |
|---|---|
| RPM | 每分钟请求数 |
| TPM | 每分钟 token 数（输入 + 输出） |
| 并发 | 在途请求数 |
| 日预算 | 按金额 |

## 6.6 预扣 + 结算

流式请求在结束前拿不到准确 usage，**不预扣必然超卖**：

```
1. 估算输入 token：est_in = tokenizer(messages)
2. 预扣：reserve = est_in + maxTokens（或默认上限）
   预扣失败 → 429
3. 调用上游
4. 结算：settle = usage.in + usage.out
   返还：reserve - settle
5. 拿不到 usage → 估算并标记 estimated=true
```

单机用滑动窗口；多副本用 Redis Lua 保证原子性：

```lua
-- KEYS[1] = quota key, ARGV[1] = delta, ARGV[2] = limit, ARGV[3] = ttl
local used = tonumber(redis.call('GET', KEYS[1]) or '0')
if used + tonumber(ARGV[1]) > tonumber(ARGV[2]) then
  return 0
end
redis.call('INCRBY', KEYS[1], ARGV[1])
redis.call('EXPIRE', KEYS[1], ARGV[3])
return 1
```

## 6.7 精度

- 优先用厂商返回的 `usage`（唯一可信来源）；
- 无 usage 时用 tokenizer 估算，按厂商维护校准系数；
- 计量结果标记 `source=provider|estimated`，账单侧区别对待；
- 目标误差 < 2%，用真实账单回归验证。

## 6.8 降级

Redis 不可用时：本地令牌桶继续限流，策略可配：

- `fail-open`：放行 + 告警（默认）；
- `fail-close`：拒绝。

默认放行的理由：配额系统的可用性不该低于业务本身，宁可少收钱，不可让业务全挂。

为什么不一开始就做分布式？见 [ADR-0004](adr/0004-quota-single-node.md)。

---

**相关文档**：[04 流式代理](04-streaming.md) ｜ [07 缓存与内容安全](07-cache-guard.md) ｜ [ADR-0004](adr/0004-quota-single-node.md)

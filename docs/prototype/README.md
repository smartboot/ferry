# Ferry · 原型集

> 状态:原型(prototype),假数据,用于在接真实接口之前验证交互形态。

## 页面

| 文件 | 页 | 解决的问题 |
|---|---|---|
| `playground.html` | 试调用台 | 改配置 / 接入旅程闭环:选入口+模型+消费 Key,发一条测试请求,观察路由决策(候选链)→每跳瀑布→token/成本→原始响应(JSON / SSE / 报文 / 响应头)。附 curl / Java / Python 接入示例,一键复制。 |
| `troubleshoot.html` | 值班排障台 | M4 两条 P1 断点闭环:失败根因分类(客户端/上游key失效/上游5xx/网络/超时)+时间窗切换+自动刷新+搜索过滤+点击单行展开候选链+事件横幅(上游抖动提醒)。 |

## 打开方式

直接双击用浏览器打开,或从项目根:

```sh
open docs/prototype/playground.html
open docs/prototype/troubleshoot.html
```

两个页面通过侧栏「试调用 ↔ 值班排障」互跳,其余导航项灰掉并提示"静态原型——未接线"。

## 视觉一致性

- 色板与侧栏/顶栏/卡片与现有 `/admin/console` 一致(230px 白侧栏、#3478F6 主蓝、13px 圆角卡片、弧形绸带背景、系统+苹方字体)
- 错误分类色为状态专用,不进入系列取色(客户端/鉴权=#F5A623,上游key失效=#E86FA8,上游5xx=#EF5350,网络=#7C8CA6)
- 堆叠图段间 2px 留缝,图例带直接标注,悬停层 tooltip,状态码配文本(不"颜色唯一编码")

## 数据与交互

- 全部本地生成,不请求任何后端。
- playground:每个模型( gpt-4o / deepseek-v3 / claude-sonnet / qwen-max)预置一条确定性剧本:401降级、直连、缓存命中、候选耗尽;stream 开关切 SSE 视图(分片追加)。
- troubleshoot:24h 种子~320 条 + 近 2 分钟 qwen-main 上游抖动剧本(6 条,前 4 条被 fallback 兜住、后 2 条候选耗尽)+ 每 3s 注入 1~2 条新请求;时间窗 5m/1h/24h/自启动;过滤(模型/Key/状态/错误分类/关键词);事件横幅自动出现;点击图例或"查看受影响请求"过滤尾迹表。

## 验证清单

- [x] `node` 语法校验通过(两份内嵌脚本)
- [x] Chrome headless `--dump-dom` 确认:76 条窗口请求 / 表格渲染 60 行 / 错误分类与事件横幅文本正确 / 趋势图堆叠桶与悬停提示存在
- [x] 截图目检:布局、侧栏、卡片、KPI、表格字段与现网控制台视觉语言一致

## 后续接真数据的断点(如决定推进)

- playground 接 Ferry 自身数据面 `/v1/chat/completions` (或 `/v1/messages`):只需把 `send` 阶段替换为真实 `fetch`,瀑布用 `x-ferry-attempts` + `x-ferry-service` + `x-ferry-upstream-model` 等响应头还原,成本用 `/admin/metrics` 或当前单价表折算。
- troubleshoot 接 `/admin/logs`(最近请求) + `/admin/usage`(按窗口聚合);时间窗改为后端计算;事件横幅改为 5xx 连续阈值触发。
- 两页都不动现有管理台路由,可以新增路由 `/playground` / `/troubleshoot` 直接挂载到 Shell nav。

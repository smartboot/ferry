/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.api;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.ferry.metrics.UsageMetrics;

/**
 * {@code GET /api/v1/metrics}：Prometheus 文本视图（String 返回 → text/plain）。
 * <p>
 * 挂在公开面（{@link ApiInterceptor} 的鉴权语义：Authorization 优先——Prometheus
 * 抓取带 {@code Authorization: Bearer <管理密钥>}；未传时回落登录会话）。观测端点
 * 属于机器消费面，与五类资源接口同面，不放在仅会话的 {@code /admin}。
 */
@Controller("api/v1")
public class MetricsController {

    @Autowired
    private UsageMetrics usageMetrics;

    /**
     * {@code GET /api/v1/metrics}：Prometheus 文本格式，可直接配置抓取。
     */
    @RequestMapping(value = "/metrics", method = RequestMethod.GET)
    public String metrics() {
        return usageMetrics.prometheus();
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setUsageMetrics(UsageMetrics usageMetrics) {
        this.usageMetrics = usageMetrics;
    }
}

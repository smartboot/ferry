/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.metrics;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.Assert;
import org.junit.Test;

/**
 * UsageMetrics 的口径单测：终态只计一次、归因、失败与 token 覆盖率。
 */
public class UsageMetricsTest {

    @Test
    public void completionIsCountedOnceOnFinalServiceRow() {
        UsageMetrics metrics = new UsageMetrics();
        metrics.requestStarted("chat", "m1", "abcd1234");
        metrics.retrySwitch("chat", "m1", "primary");
        metrics.upstreamAttemptFailed("chat", "m1", "primary");
        metrics.requestCompleted("chat", "m1", "abcd1234", "backup", 200, 120, 45, 2048, 3L, 5L);

        JSONObject usage = JSON.parseObject(metrics.usageJson());
        Assert.assertEquals(0, usage.getLongValue("inFlight"));
        Assert.assertEquals(2, usage.getJSONArray("routes").size());

        JSONObject primary = route(usage, "primary");
        Assert.assertEquals("失败候选只归因 upstreamFailures，不占终态 requests", 0L, primary.getLongValue("requests"));
        Assert.assertEquals(1L, primary.getLongValue("upstreamFailures"));
        Assert.assertEquals(1L, primary.getLongValue("retries"));

        JSONObject backup = route(usage, "backup");
        Assert.assertEquals(1L, backup.getLongValue("requests"));
        Assert.assertEquals(1L, backup.getLongValue("success"));
        Assert.assertEquals(0L, backup.getLongValue("failed"));
        Assert.assertEquals(1L, backup.getLongValue("withUsage"));
        Assert.assertEquals(3L, backup.getLongValue("promptTokens"));
        Assert.assertEquals(5L, backup.getLongValue("completionTokens"));
        Assert.assertEquals(120L, backup.getLongValue("avgDurationMs"));
        Assert.assertEquals(45L, backup.getLongValue("avgFirstByteMs"));
        Assert.assertEquals(2048L, backup.getLongValue("bytesOut"));

        Assert.assertEquals("inFlight 起止对称", 0L, metrics.totalInflight());
    }

    @Test
    public void neverConnectedRequestsLandOnGatewayRow() {
        UsageMetrics metrics = new UsageMetrics();
        metrics.requestStarted("chat", "m1", "abcd1234");
        metrics.requestCompleted("chat", "m1", "abcd1234", null, 502, 30, null, 0, null, null);

        JSONObject usage = JSON.parseObject(metrics.usageJson());
        JSONObject gateway = route(usage, UsageMetrics.GATEWAY_ROW);
        Assert.assertEquals(1L, gateway.getLongValue("requests"));
        Assert.assertEquals(1L, gateway.getLongValue("failed"));
        Assert.assertEquals("无 usage 的终态不该出现 token 字段", null, gateway.get("promptTokens"));
    }

    @Test
    public void keyStatsTrackRejectedAndFailed() {
        UsageMetrics metrics = new UsageMetrics();
        metrics.requestStarted("chat", "m1", "abcd1234");
        metrics.requestCompleted("chat", "m1", "abcd1234", "only", 500, 10, null, 0, null, null);
        metrics.requestRejected("chat", "abcd1234");
        metrics.requestRejected("chat", "abcd1234");

        JSONObject usage = JSON.parseObject(metrics.usageJson());
        JSONObject key = usage.getJSONArray("keys").getJSONObject(0);
        Assert.assertEquals("chat", key.getString("api"));
        Assert.assertEquals("abcd1234", key.getString("keyHash"));
        Assert.assertEquals(1L, key.getLongValue("requests"));
        Assert.assertEquals(1L, key.getLongValue("failed"));
        Assert.assertEquals(2L, key.getLongValue("rejected"));
    }

    @Test
    public void prometheusViewMatchesJsonDimensions() {
        UsageMetrics metrics = new UsageMetrics();
        metrics.requestStarted("chat", "m1", "abcd1234");
        metrics.requestCompleted("chat", "m1", "abcd1234", "only", 200, 100, 50, 4096, 3L, 5L);

        String prometheus = metrics.prometheus();
        Assert.assertTrue(prometheus.contains("ferry_inflight 0"));
        Assert.assertTrue(prometheus.contains(
                "ferry_requests_total{api=\"chat\",model=\"m1\",service=\"only\"} 1"));
        Assert.assertTrue(prometheus.contains(
                "ferry_requests_success_total{api=\"chat\",model=\"m1\",service=\"only\"} 1"));
        Assert.assertTrue(prometheus.contains(
                "ferry_tokens_prompt_total{api=\"chat\",model=\"m1\",service=\"only\"} 3"));
        Assert.assertTrue(prometheus.contains(
                "ferry_tokens_completion_total{api=\"chat\",model=\"m1\",service=\"only\"} 5"));
        Assert.assertTrue(prometheus.contains(
                "ferry_duration_ms_avg{api=\"chat\",model=\"m1\",service=\"only\"} 100"));
    }

    @Test
    public void labelValuesAreEscaped() {
        UsageMetrics metrics = new UsageMetrics();
        metrics.requestCompleted("a\"p\\i", "m1", "x", "only", 200, 1, null, 0, null, null);
        String prometheus = metrics.prometheus();
        Assert.assertTrue("标签值需要转义引号与反斜杠", prometheus.contains("api=\"a\\\"p\\\\i\""));
    }

    private static JSONObject route(JSONObject usage, String service) {
        for (int i = 0; i < usage.getJSONArray("routes").size(); i++) {
            JSONObject route = usage.getJSONArray("routes").getJSONObject(i);
            if (service.equals(route.getString("service"))) {
                return route;
            }
        }
        throw new AssertionError("route row not found: " + service + " in " + usage.toJSONString());
    }
}

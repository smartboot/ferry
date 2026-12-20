/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.metrics;

/**
 * 一次转发的终态快照（值对象，写后不可变）。数据面（DataPlaneController）在终态收口时
 * 从 {@code ForwardContext} 填一个交给 {@link UsageMetrics}——
 * 指标记录不再背 14 个散参数，口径变更只动这里。
 * <ul>
 *   <li>归因维度：api / model / keyHash / service（终态候选，null = 一个候选都没连上）/ upstreamModel；</li>
 *   <li>终态量：status（客户端最终收到的状态码）、durationMs、firstByteMs（null = 没到首字）、bytesOut；</li>
 *   <li>token 四元组：promptTokens / completionTokens 为 null = 本次无 usage；
 *       cacheWrite / cacheRead 仅在有 usage 时有意义。</li>
 * </ul>
 */
public final class RequestOutcome {
    public final String api;
    public final String model;
    public final String keyHash;
    /** 终态 service（当前候选名）；null = 一个候选都没连上（归到 GATEWAY_ROW）。 */
    public final String service;
    /** 终态候选发往上游的模型名（计费归因维度；null = 没到候选）。 */
    public final String upstreamModel;
    public final int status;
    public final long durationMs;
    public final Long firstByteMs;
    public final long bytesOut;
    public final Long promptTokens;
    public final Long completionTokens;
    public final long cacheWriteTokens;
    public final long cacheReadTokens;

    public RequestOutcome(String api, String model, String keyHash, String service,
                          String upstreamModel, int status, long durationMs, Long firstByteMs,
                          long bytesOut, Long promptTokens, Long completionTokens,
                          long cacheWriteTokens, long cacheReadTokens) {
        this.api = api;
        this.model = model;
        this.keyHash = keyHash;
        this.service = service;
        this.upstreamModel = upstreamModel;
        this.status = status;
        this.durationMs = durationMs;
        this.firstByteMs = firstByteMs;
        this.bytesOut = bytesOut;
        this.promptTokens = promptTokens;
        this.completionTokens = completionTokens;
        this.cacheWriteTokens = cacheWriteTokens;
        this.cacheReadTokens = cacheReadTokens;
    }
}

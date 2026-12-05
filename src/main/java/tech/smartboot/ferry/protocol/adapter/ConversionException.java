/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.protocol.adapter;

/**
 * 协议转换失败：请求里的语义无法无损映射到目标协议（工具调用、图像块、结构化输出等）。
 * <p>
 * 语义（ADR-010 / request-lifecycle）：**明确报错，不静默丢弃**。
 * 转发层捕获后跳过该候选；所有可转换候选都失败时以 400 把原因回给客户端。
 * 流式中途的转换失败走"已开始响应只能按客户端协议终止"路径，不是这个异常的责任。
 */
public final class ConversionException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public ConversionException(String message) {
        super(message);
    }
}

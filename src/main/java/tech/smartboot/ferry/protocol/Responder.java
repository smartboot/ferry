/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.protocol;

import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.HttpResponse;

import java.io.IOException;
import java.nio.charset.Charset;

/**
 * 统一响应输出与错误体形状的唯一归属。
 * <p>
 * 错误体按<b>客户端协议</b>出形状：openai 形态 {@code {"error":{...}}}（现成 SDK
 * openai-java / langchain 能直接解析）；anthropic 形态
 * {@code {"type":"error","error":{...}}}（OpenAI 形状会让 Anthropic SDK 解析失败，反之亦然）。
 * 不知道客户端协议的场景（如数据面兜底 404）用 openai 默认形态。
 * <p>
 * 网关自己产生的错误走 {@link #gatewayError}（SSE 中断帧走 {@link #interruptionFrame}），
 * 转发层不再各自拼错误体。
 */
public final class Responder {
    private static final Logger LOGGER = LoggerFactory.getLogger(Responder.class);
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private Responder() {
    }

    public static void json(HttpRequest request, int status, String body) {
        HttpResponse response = request.getResponse();
        try {
            byte[] bytes = body.getBytes(UTF8);
            response.setHttpStatus(status, reason(status));
            response.setHeader("Content-Type", "application/json;charset=utf-8");
            response.setHeader("Content-Length", String.valueOf(bytes.length));
            response.write(bytes);
        } catch (IOException e) {
            LOGGER.debug("写响应失败: {}", e.getMessage());
        } finally {
            response.close();
        }
    }

    /**
     * openai 默认形态的错误响应（客户端协议未知时的兜底）。
     */
    public static void error(HttpRequest request, int status, String message, String type, String code) {
        error(request, Protocol.OPENAI, status, message, type, code);
    }

    /**
     * 按客户端协议出形状的错误响应。anthropic 形态没有 code 字段（协议里不存在），忽略之。
     */
    public static void error(HttpRequest request, String clientProtocol, int status,
                             String message, String type, String code) {
        json(request, status, errorBody(clientProtocol, message, type, code));
    }

    /**
     * 网关自己写的错误响应（非就绪 503、候选耗尽 502、shutdown 503 等）：
     * type 统一按协议取网关语义（openai gateway_error / anthropic api_error）。
     */
    public static void gatewayError(HttpRequest request, String clientProtocol, int status, String message) {
        error(request, clientProtocol, status, message,
                Protocol.isAnthropic(clientProtocol) ? "api_error" : "gateway_error", null);
    }

    /**
     * 错误体 JSON 文本，按客户端协议出形状。
     */
    static String errorBody(String clientProtocol, String message, String type, String code) {
        StringBuilder sb = new StringBuilder(160);
        if (Protocol.isAnthropic(clientProtocol)) {
            sb.append("{\"type\":\"error\",\"error\":{\"type\":\"").append(type).append("\",\"message\":\"");
            escape(sb, message);
            sb.append("\"}}");
            return sb.toString();
        }
        sb.append("{\"error\":{\"message\":\"");
        escape(sb, message);
        sb.append("\",\"type\":\"").append(type).append('"');
        if (code != null) {
            sb.append(",\"code\":\"").append(code).append('"');
        }
        sb.append("}}");
        return sb.toString();
    }

    /**
     * 流式中途上游中断时，按<b>客户端协议</b>补的 SSE 异常终态帧——客户端在事件流上
     * 收到一个明确的 error 事件，而不是连接无声断掉。
     */
    public static byte[] interruptionFrame(String clientProtocol) {
        if (Protocol.isAnthropic(clientProtocol)) {
            return ("event: error\ndata: " + errorBody(Protocol.ANTHROPIC, "upstream interrupted", "api_error", null)
                    + "\n\n").getBytes(UTF8);
        }
        return ("data: " + errorBody(Protocol.OPENAI, "upstream interrupted", "gateway_error", null)
                + "\n\n").getBytes(UTF8);
    }

    /**
     * 状态行里的原因短语。漏掉的码会退回 "OK"，
     * 于是 {@code 501 OK} 这种自相矛盾的状态行就发出去了。
     */
    private static String reason(int status) {
        switch (status) {
            case 200:
                return "OK";
            case 400:
                return "Bad Request";
            case 401:
                return "Unauthorized";
            case 403:
                return "Forbidden";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            case 409:
                return "Conflict";
            case 413:
                return "Payload Too Large";
            case 415:
                return "Unsupported Media Type";
            case 429:
                return "Too Many Requests";
            case 500:
                return "Internal Server Error";
            case 501:
                return "Not Implemented";
            case 502:
                return "Bad Gateway";
            case 503:
                return "Service Unavailable";
            case 504:
                return "Gateway Timeout";
            default:
                return "Unknown";
        }
    }

    private static void escape(StringBuilder sb, String text) {
        if (text == null) {
            return;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
    }
}

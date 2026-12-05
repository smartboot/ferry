/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.HttpResponse;

import java.io.IOException;
import java.nio.charset.Charset;

/**
 * 统一响应输出。错误体一律用 OpenAI 的 error 结构，
 * 这样现成的 SDK（openai-java / langchain）能直接解析出 message，不用为网关单独写分支。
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

    public static void error(HttpRequest request, int status, String message, String type, String code) {
        error(request, status, message, type, code, -1);
    }

    /**
     * 带 Retry-After（秒）的错误响应；retryAfterSeconds &lt;= 0 时忽略该头。
     */
    public static void error(HttpRequest request, int status, String message, String type, String code,
                             long retryAfterSeconds) {
        HttpResponse response = request.getResponse();
        if (retryAfterSeconds > 0) {
            response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        }
        StringBuilder sb = new StringBuilder(160);
        sb.append("{\"error\":{\"message\":\"");
        escape(sb, message);
        sb.append("\",\"type\":\"").append(type).append('"');
        if (code != null) {
            sb.append(",\"code\":\"").append(code).append('"');
        }
        sb.append("}}");
        json(request, status, sb.toString());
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

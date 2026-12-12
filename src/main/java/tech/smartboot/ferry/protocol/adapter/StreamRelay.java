/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.protocol.adapter;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.ferry.protocol.Protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * 上游流式响应 → 客户端流式响应的单请求转换器。四个方向（clientProtocol × upstreamProtocol）：
 * <ul>
 *   <li>同协议 openai：字节原样透传，旁路解析 [DONE] 与 usage 帧；</li>
 *   <li>同协议 anthropic：字节原样透传，旁路解析 message_stop 与 usage；</li>
 *   <li>openai → anthropic：chat.completion.chunk → message_start / content_block_delta /
 *       message_delta / message_stop 事件；</li>
 *   <li>anthropic → openai：上述事件反向 → chat.completion.chunk + [DONE]。</li>
 * </ul>
 * 每个请求一个实例，非线程安全（上游回调天然串行）。SSE 解析按事件增量，跨网络 chunk 安全；
 * 单行超长（&gt; 16KB）按无法解析处理（透传方向不受影响——只有转换方向依赖解析）。
 */
public abstract class StreamRelay {
    static final Charset UTF8 = Charset.forName("UTF-8");

    /**
     * 处理上游流字节，返回应写给客户端的字节（透传方向就是输入本身，转换方向是增量产物）。
     */
    public final byte[] accept(byte[] upstreamBytes) {
        return onUpstream(upstreamBytes);
    }

    /**
     * 上游流结束。返回要补写的收尾字节：正常收尾的结束事件、或上游截断时按
     * <b>客户端协议</b>补的异常终态帧（request-lifecycle §6.5：响应已提交后只能按
     * 客户端协议终止）。
     */
    public final byte[] finish() {
        return onUpstreamEnd();
    }

    /**
     * 上游是否已发出协议完成信号（[DONE] / message_stop）。
     */
    public abstract boolean complete();

    /**
     * 从流里归集到的 usage，四元组口径 {@code [总输入, 输出, 缓存写入, 缓存读取]}：
     * 总输入含缓存读取部分（OpenAI prompt_tokens 即此口径；Anthropic 需把
     * input/creation/read 相加）。缓存写入仅 Anthropic 报告。null = 上游没给。
     */
    public abstract long[] usage();

    /** 透传方向直接回吐字节；转换方向解析成事件。 */
    abstract byte[] onUpstream(byte[] bytes);

    abstract byte[] onUpstreamEnd();

    // ------------------------------------------------------------------ usage 解析（跨实现共享）

    /**
     * OpenAI usage 对象 → 四元组 {@code [prompt(总), completion, 0, cached]}。
     * cached 来自 prompt_tokens_details.cached_tokens（OpenAI 只报读缓存）。
     * 缺关键字段返回 null。
     */
    public static long[] openAiUsageOf(JSONObject usage) {
        if (usage == null) {
            return null;
        }
        Long prompt = usage.getLong("prompt_tokens");
        Long completion = usage.getLong("completion_tokens");
        if (prompt == null || completion == null) {
            return null;
        }
        long cached = 0;
        JSONObject details = usage.getJSONObject("prompt_tokens_details");
        if (details != null) {
            Long cachedTokens = details.getLong("cached_tokens");
            if (cachedTokens != null) {
                cached = Math.max(0, Math.min(cachedTokens, prompt));
            }
        }
        return new long[]{prompt, completion, 0, cached};
    }

    /**
     * Anthropic 入侧 usage 对象 → {@code [总输入, cache_creation, cache_read]}
     * （Anthropic 的 input_tokens 不含缓存部分，总输入 = 三者相加）。null = 没有 usage。
     */
    public static long[] anthropicInputUsageOf(JSONObject usage) {
        if (usage == null) {
            return null;
        }
        Long input = usage.getLong("input_tokens");
        if (input == null) {
            return null;
        }
        long write = 0;
        long read = 0;
        Long creation = usage.getLong("cache_creation_input_tokens");
        if (creation != null) {
            write = Math.max(0, creation);
        }
        Long cacheRead = usage.getLong("cache_read_input_tokens");
        if (cacheRead != null) {
            read = Math.max(0, cacheRead);
        }
        return new long[]{Math.max(0, input) + write + read, write, read};
    }

    // ------------------------------------------------------------------ 工厂

    public static StreamRelay create(String clientProtocol, String upstreamProtocol, String publicModel) {
        boolean anthropicClient = Protocol.isAnthropic(clientProtocol);
        boolean anthropicUpstream = Protocol.isAnthropic(upstreamProtocol);
        if (anthropicClient && anthropicUpstream) {
            return new AnthropicPassthrough();
        }
        if (!anthropicClient && !anthropicUpstream) {
            return new OpenAiPassthrough();
        }
        return anthropicClient
                ? new OpenAiToAnthropic(publicModel)
                : new AnthropicToOpenAi(publicModel);
    }

    // ------------------------------------------------------------------ SSE 帧工具

    static byte[] openAiFrame(Object payload) {
        return ("data: " + JSON.toJSONString(payload) + "\n\n").getBytes(UTF8);
    }

    /** [DONE] 不是 JSON，单独构造。 */
    static byte[] openAiDoneFrame() {
        return "data: [DONE]\n\n".getBytes(UTF8);
    }

    static byte[] anthropicFrame(String event, Object payload) {
        return ("event: " + event + "\ndata: " + JSON.toJSONString(payload) + "\n\n").getBytes(UTF8);
    }

    static byte[] join(byte[] first, byte[] second) {
        if (first == null || first.length == 0) {
            return second;
        }
        if (second == null || second.length == 0) {
            return first;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(first.length + second.length);
        out.write(first, 0, first.length);
        out.write(second, 0, second.length);
        return out.toByteArray();
    }

    /**
     * 通用 SSE 事件解析器：字节 → (event, data) 事件。跨 chunk 安全，CRLF 兼容，
     * 注释行（冒号开头）忽略，超长行按事件边界安全跳过。
     */
    abstract static class SseParser {
        private static final int LINE_CAP = 16 * 1024;
        private final StringBuilder line = new StringBuilder(128);
        private String eventName;
        private final List<String> dataLines = new ArrayList<String>(2);
        private boolean overflow;

        final void feed(byte[] bytes) {
            for (byte value : bytes) {
                if (value == '\n') {
                    endOfLine();
                } else if (line.length() < LINE_CAP) {
                    line.append((char) (value & 0xff));
                } else {
                    overflow = true;
                }
            }
        }

        private void endOfLine() {
            String current = line.toString();
            line.setLength(0);
            if (current.endsWith("\r")) {
                current = current.substring(0, current.length() - 1);
            }
            if (current.isEmpty()) {
                if (!dataLines.isEmpty() || eventName != null) {
                    if (overflow) {
                        overflowEvent();
                    } else {
                        StringBuilder data = new StringBuilder();
                        for (int i = 0; i < dataLines.size(); i++) {
                            if (i > 0) {
                                data.append('\n');
                            }
                            data.append(dataLines.get(i));
                        }
                        onEvent(eventName, data.toString());
                    }
                }
                eventName = null;
                dataLines.clear();
                overflow = false;
                return;
            }
            if (current.startsWith("event:")) {
                eventName = current.substring(6).trim();
            } else if (current.startsWith("data:")) {
                dataLines.add(current.substring(5).trim());
            }
            // 其余行（注释、id、retry）忽略
        }

        /** 超长事件的兜底：默认按丢弃处理。 */
        void overflowEvent() {
        }

        abstract void onEvent(String event, String data);
    }

    // ------------------------------------------------------------------ 同协议：透传 + 旁路解析

    /**
     * openai → openai：字节透传；[DONE] 判完成；带 usage 的 data 帧归集 token。
     */
    static final class OpenAiPassthrough extends StreamRelay {
        private final CompletionScan scanner = new CompletionScan();

        @Override
        byte[] onUpstream(byte[] bytes) {
            scanner.feed(bytes);
            return bytes;
        }

        @Override
        byte[] onUpstreamEnd() {
            if (complete()) {
                return new byte[0];
            }
            JSONObject error = new JSONObject();
            JSONObject detail = new JSONObject();
            detail.put("message", "upstream stream ended before [DONE]");
            error.put("error", detail);
            return openAiFrame(error);
        }

        @Override
        public boolean complete() {
            return scanner.done;
        }

        @Override
        public long[] usage() {
            return scanner.usage;
        }

        private static final class CompletionScan extends SseParser {
            boolean done;
            long[] usage;

            @Override
            void onEvent(String event, String data) {
                if ("[DONE]".equals(data)) {
                    done = true;
                    return;
                }
                if (data.contains("\"usage\"")) {
                    try {
                        JSONObject json = JSON.parseObject(data);
                        JSONObject usageJson = json == null ? null : json.getJSONObject("usage");
                        usage = openAiUsageOf(usageJson);
                    } catch (RuntimeException ignored) {
                        // 解析失败的 usage 帧只影响统计，不影响转发
                    }
                }
            }
        }
    }

    /**
     * anthropic → anthropic：字节透传；message_stop 判完成；message_start / message_delta 归集 usage。
     */
    static final class AnthropicPassthrough extends StreamRelay {
        private final State parser = new State();

        @Override
        byte[] onUpstream(byte[] bytes) {
            parser.feed(bytes);
            return bytes;
        }

        @Override
        byte[] onUpstreamEnd() {
            if (complete()) {
                return new byte[0];
            }
            return anthropicFrame("error", truncatedAnthropicError());
        }

        @Override
        public boolean complete() {
            return parser.stopped;
        }

        @Override
        public long[] usage() {
            if (parser.inputTokens < 0 || parser.outputTokens < 0) {
                return null;
            }
            return new long[]{parser.inputTokens, parser.outputTokens,
                    parser.cacheWriteTokens, parser.cacheReadTokens};
        }

        static JSONObject truncatedAnthropicError() {
            JSONObject payload = new JSONObject();
            payload.put("type", "error");
            JSONObject error = new JSONObject();
            error.put("type", "api_error");
            error.put("message", "upstream stream ended before message_stop");
            payload.put("error", error);
            return payload;
        }

        private static final class State extends SseParser {
            boolean stopped;
            long inputTokens = -1;      // 总输入（input + cache_creation + cache_read）
            long outputTokens = -1;
            long cacheWriteTokens;
            long cacheReadTokens;

            @Override
            void onEvent(String event, String data) {
                if ("message_stop".equals(event)) {
                    stopped = true;
                    return;
                }
                if ("message_start".equals(event)) {
                    JSONObject json = parse(data);
                    JSONObject message = json == null ? null : json.getJSONObject("message");
                    JSONObject usage = message == null ? null : message.getJSONObject("usage");
                    long[] input = anthropicInputUsageOf(usage);
                    if (input != null) {
                        inputTokens = input[0];
                        cacheWriteTokens = input[1];
                        cacheReadTokens = input[2];
                    }
                } else if ("message_delta".equals(event)) {
                    JSONObject json = parse(data);
                    JSONObject usage = json == null ? null : json.getJSONObject("usage");
                    Long output = usage == null ? null : usage.getLong("output_tokens");
                    if (output != null) {
                        outputTokens = output;
                    }
                }
            }

            private static JSONObject parse(String data) {
                try {
                    return JSON.parseObject(data);
                } catch (RuntimeException e) {
                    return null;
                }
            }
        }
    }

    // ------------------------------------------------------------------ 跨协议：openai 上游 → anthropic 客户端

    /**
     * openai chunk 流 → anthropic 事件流。事件序列严格按 Anthropic 语义：
     * message_start → content_block_start → content_block_delta* → content_block_stop →
     * message_delta(usage) → message_stop。
     */
    static final class OpenAiToAnthropic extends StreamRelay {
        private final String publicModel;
        private final State parser = new State();

        OpenAiToAnthropic(String publicModel) {
            this.publicModel = publicModel;
        }

        @Override
        byte[] onUpstream(byte[] bytes) {
            parser.feed(bytes);
            return parser.takeOutput();
        }

        @Override
        byte[] onUpstreamEnd() {
            byte[] tail = complete()
                    ? new byte[0]
                    : anthropicFrame("error", AnthropicPassthrough.truncatedAnthropicError());
            return join(takePending(), tail);
        }

        private byte[] takePending() {
            byte[] pending = parser.takeOutput();
            return pending == null ? new byte[0] : pending;
        }

        @Override
        public boolean complete() {
            return parser.stopped;
        }

        @Override
        public long[] usage() {
            if (parser.promptTokens < 0 || parser.completionTokens < 0) {
                return null;
            }
            return new long[]{parser.promptTokens, parser.completionTokens, 0, parser.cacheReadTokens};
        }

        private final class State extends SseParser {
            private final ByteArrayOutputStream output = new ByteArrayOutputStream(1024);
            private String messageId;
            private boolean opened;
            private boolean blockOpened;
            private String stopReason = "end_turn";
            private long promptTokens = -1;
            private long completionTokens = -1;
            private long cacheReadTokens;
            boolean stopped;

            @Override
            void onEvent(String event, String data) {
                if ("[DONE]".equals(data)) {
                    closeStream();
                    return;
                }
                JSONObject chunk;
                try {
                    chunk = JSON.parseObject(data);
                } catch (RuntimeException e) {
                    return;
                }
                if (chunk == null) {
                    return;
                }
                if (chunk.getString("id") != null) {
                    messageId = chunk.getString("id");
                }
                JSONObject usage = chunk.getJSONObject("usage");
                if (usage != null) {
                    long[] tokens = openAiUsageOf(usage);
                    if (tokens != null) {
                        promptTokens = tokens[0];
                        completionTokens = tokens[1];
                        cacheReadTokens = tokens[3];
                    }
                }
                JSONArray choices = chunk.getJSONArray("choices");
                if (choices == null) {
                    return;
                }
                for (int i = 0; i < choices.size(); i++) {
                    JSONObject choice = choices.getJSONObject(i);
                    JSONObject delta = choice.getJSONObject("delta");
                    if (delta != null && delta.getString("content") != null) {
                        ensureOpened();
                        JSONObject payload = new JSONObject();
                        payload.put("type", "content_block_delta");
                        payload.put("index", 0);
                        JSONObject textDelta = new JSONObject();
                        textDelta.put("type", "text_delta");
                        textDelta.put("text", delta.getString("content"));
                        payload.put("delta", textDelta);
                        write(anthropicFrame("content_block_delta", payload));
                    }
                    if (choice.getString("finish_reason") != null) {
                        stopReason = MessageConverter.stopReasonFromFinishReason(choice.getString("finish_reason"));
                    }
                }
            }

            private void ensureOpened() {
                if (opened) {
                    return;
                }
                opened = true;
                JSONObject message = new JSONObject();
                message.put("id", messageId == null ? "msg_ferry" : messageId);
                message.put("type", "message");
                message.put("role", "assistant");
                message.put("model", publicModel);
                message.put("content", new JSONArray());
                message.put("stop_reason", null);
                message.put("stop_sequence", null);
                JSONObject usage = new JSONObject();
                usage.put("input_tokens", promptTokens < 0 ? 0 : promptTokens);
                usage.put("output_tokens", 1);
                message.put("usage", usage);
                JSONObject start = new JSONObject();
                start.put("type", "message_start");
                start.put("message", message);
                write(anthropicFrame("message_start", start));

                JSONObject block = new JSONObject();
                block.put("type", "text");
                block.put("text", "");
                JSONObject blockStart = new JSONObject();
                blockStart.put("type", "content_block_start");
                blockStart.put("index", 0);
                blockStart.put("content_block", block);
                write(anthropicFrame("content_block_start", blockStart));
                blockOpened = true;
            }

            private void closeStream() {
                if (stopped) {
                    return;
                }
                stopped = true;
                if (blockOpened) {
                    JSONObject blockStop = new JSONObject();
                    blockStop.put("type", "content_block_stop");
                    blockStop.put("index", 0);
                    write(anthropicFrame("content_block_stop", blockStop));
                }
                JSONObject delta = new JSONObject();
                delta.put("stop_reason", stopReason);
                delta.put("stop_sequence", null);
                JSONObject messageDelta = new JSONObject();
                messageDelta.put("type", "message_delta");
                messageDelta.put("delta", delta);
                JSONObject usage = new JSONObject();
                usage.put("input_tokens", promptTokens < 0 ? 0 : promptTokens);
                usage.put("output_tokens", completionTokens < 0 ? 0 : completionTokens);
                messageDelta.put("usage", usage);
                write(anthropicFrame("message_delta", messageDelta));

                JSONObject messageStop = new JSONObject();
                messageStop.put("type", "message_stop");
                write(anthropicFrame("message_stop", messageStop));
            }

            private void write(byte[] frame) {
                output.write(frame, 0, frame.length);
            }

            byte[] takeOutput() {
                byte[] bytes = output.toByteArray();
                output.reset();
                return bytes;
            }
        }
    }

    // ------------------------------------------------------------------ 跨协议：anthropic 上游 → openai 客户端

    /**
     * anthropic 事件流 → openai chunk 流。message_stop → 最终 chunk + usage chunk + [DONE]。
     */
    static final class AnthropicToOpenAi extends StreamRelay {
        private final String publicModel;
        private final State parser = new State();

        AnthropicToOpenAi(String publicModel) {
            this.publicModel = publicModel;
        }

        @Override
        byte[] onUpstream(byte[] bytes) {
            parser.feed(bytes);
            return parser.takeOutput();
        }

        @Override
        byte[] onUpstreamEnd() {
            if (complete()) {
                return takePending();
            }
            JSONObject error = new JSONObject();
            JSONObject detail = new JSONObject();
            detail.put("message", "upstream stream ended before message_stop");
            error.put("error", detail);
            return join(takePending(), openAiFrame(error));
        }

        private byte[] takePending() {
            byte[] pending = parser.takeOutput();
            return pending == null ? new byte[0] : pending;
        }

        @Override
        public boolean complete() {
            return parser.stopped;
        }

        @Override
        public long[] usage() {
            if (parser.inputTokens < 0 || parser.outputTokens < 0) {
                return null;
            }
            return new long[]{parser.inputTokens, parser.outputTokens,
                    parser.cacheWriteTokens, parser.cacheReadTokens};
        }

        private final class State extends SseParser {
            private final ByteArrayOutputStream output = new ByteArrayOutputStream(1024);
            private String messageId;
            private boolean opened;
            private String finishReason;
            private long inputTokens = -1;
            private long outputTokens = -1;
            private long cacheWriteTokens;
            private long cacheReadTokens;
            boolean stopped;

            @Override
            void onEvent(String event, String data) {
                if ("error".equals(event)) {
                    JSONObject payload = new JSONObject();
                    JSONObject detail = new JSONObject();
                    detail.put("message", "upstream stream error");
                    payload.put("error", detail);
                    write(openAiFrame(payload));
                    write(openAiDoneFrame());
                    stopped = true;
                    return;
                }
                JSONObject json;
                try {
                    json = JSON.parseObject(data);
                } catch (RuntimeException e) {
                    return;
                }
                if (json == null) {
                    return;
                }
                String type = json.getString("type");
                if ("message_start".equals(type)) {
                    JSONObject message = json.getJSONObject("message");
                    if (message != null) {
                        messageId = message.getString("id");
                        long[] input = anthropicInputUsageOf(message.getJSONObject("usage"));
                        if (input != null) {
                            inputTokens = input[0];
                            cacheWriteTokens = input[1];
                            cacheReadTokens = input[2];
                        }
                    }
                    ensureOpened();
                } else if ("content_block_delta".equals(type)) {
                    JSONObject delta = json.getJSONObject("delta");
                    if (delta != null && "text_delta".equals(delta.getString("type"))) {
                        JSONObject contentDelta = new JSONObject();
                        contentDelta.put("content", delta.getString("text"));
                        chunk(contentDelta, null);
                    }
                } else if ("message_delta".equals(type)) {
                    JSONObject delta = json.getJSONObject("delta");
                    if (delta != null) {
                        finishReason = MessageConverter.finishReasonFromStopReason(delta.getString("stop_reason"));
                    }
                    JSONObject usage = json.getJSONObject("usage");
                    Long output = usage == null ? null : usage.getLong("output_tokens");
                    if (output != null) {
                        outputTokens = output;
                    }
                } else if ("message_stop".equals(type)) {
                    closeStream();
                }
            }

            private void ensureOpened() {
                if (opened) {
                    return;
                }
                opened = true;
                JSONObject delta = new JSONObject();
                delta.put("role", "assistant");
                delta.put("content", "");
                chunk(delta, null);
            }

            private void closeStream() {
                if (stopped) {
                    return;
                }
                stopped = true;
                JSONObject delta = new JSONObject();
                delta.put("content", "");
                chunk(delta, finishReason == null ? "stop" : finishReason);
                if (inputTokens >= 0 && outputTokens >= 0) {
                    JSONObject usageChunk = new JSONObject();
                    usageChunk.put("id", messageId == null ? "chatcmpl-ferry" : messageId);
                    usageChunk.put("object", "chat.completion.chunk");
                    usageChunk.put("created", System.currentTimeMillis() / 1000);
                    usageChunk.put("model", publicModel);
                    usageChunk.put("choices", new JSONArray());
                    JSONObject usage = new JSONObject();
                    usage.put("prompt_tokens", inputTokens);
                    usage.put("completion_tokens", outputTokens);
                    usage.put("total_tokens", inputTokens + outputTokens);
                    usageChunk.put("usage", usage);
                    write(openAiFrame(usageChunk));
                }
                write(openAiDoneFrame());
            }

            private void chunk(JSONObject delta, String finishReason) {
                JSONObject choice = new JSONObject();
                choice.put("index", 0);
                choice.put("delta", delta);
                if (finishReason != null) {
                    choice.put("finish_reason", finishReason);
                }
                JSONObject chunk = new JSONObject();
                chunk.put("id", messageId == null ? "chatcmpl-ferry" : messageId);
                chunk.put("object", "chat.completion.chunk");
                chunk.put("created", System.currentTimeMillis() / 1000);
                chunk.put("model", publicModel);
                JSONArray choices = new JSONArray();
                choices.add(choice);
                chunk.put("choices", choices);
                write(openAiFrame(chunk));
            }

            private void write(byte[] frame) {
                output.write(frame, 0, frame.length);
            }

            byte[] takeOutput() {
                byte[] bytes = output.toByteArray();
                output.reset();
                return bytes;
            }
        }
    }
}

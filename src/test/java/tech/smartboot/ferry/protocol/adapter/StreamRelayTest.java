/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.protocol.adapter;

import org.junit.Assert;
import org.junit.Test;
import tech.smartboot.ferry.protocol.Protocol;

import java.nio.charset.Charset;

/**
 * 流式转换的口径单测：跨 chunk 安全、事件序列、usage 归集、截断终态帧按客户端协议。
 */
public class StreamRelayTest {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static final String OPENAI_STREAM = ""
            + "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"}}]}\n\n"
            + "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hel\"}}]}\n\n"
            + "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"lo\"}}]}\n\n"
            + "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
            + "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"model\":\"m\",\"choices\":[],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":5}}\n\n"
            + "data: [DONE]\n\n";

    private static final String ANTHROPIC_STREAM = ""
            + "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"role\":\"assistant\",\"model\":\"m\",\"usage\":{\"input_tokens\":3,\"output_tokens\":1}}}\n\n"
            + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
            + "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"hel\"}}\n\n"
            + "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"lo\"}}\n\n"
            + "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
            + "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":5}}\n\n"
            + "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";

    /**
     * openai 上游 → anthropic 客户端：事件序列符合 Anthropic 语义，usage 归集，[DONE] 收口。
     */
    @Test
    public void openAiStreamConvertsToAnthropicEvents() {
        StreamRelay relay = StreamRelay.create(Protocol.ANTHROPIC, Protocol.OPENAI, "public-model");
        // 跨网络 chunk 切开喂入：验证增量解析
        byte[] bytes = OPENAI_STREAM.getBytes(UTF8);
        String out = new String(relay.accept(java.util.Arrays.copyOfRange(bytes, 0, 40)), UTF8)
                + new String(relay.accept(java.util.Arrays.copyOfRange(bytes, 40, 200)), UTF8)
                + new String(relay.accept(java.util.Arrays.copyOfRange(bytes, 200, bytes.length)), UTF8)
                + new String(relay.finish(), UTF8);

        Assert.assertTrue(out.contains("event: message_start\n"));
        Assert.assertTrue("首事件要带 message_start 的 id",
                out.contains("\"id\":\"c1\"") || out.contains("\"id\":"));
        Assert.assertTrue(out.contains("event: content_block_start\n"));
        Assert.assertTrue(out.contains("event: content_block_delta"));
        Assert.assertTrue("文本增量要翻译成 text_delta", out.contains("\"type\":\"text_delta\""));
        Assert.assertTrue("delta 内容要保留", out.contains("\"text\":\"hel\""));
        Assert.assertTrue(out.contains("event: content_block_stop"));
        Assert.assertTrue(out.contains("event: message_delta"));
        Assert.assertTrue("stop_reason 要映射", out.contains("\"stop_reason\":\"end_turn\""));
        Assert.assertTrue(out.contains("event: message_stop"));
        Assert.assertTrue("[DONE] 之后要收口，不再有截断帧", relay.complete());
        Assert.assertArrayEquals("usage 归集", new long[]{3, 5}, relay.usage());
        Assert.assertFalse("openai [DONE] 不应出现在 anthropic 客户端流里", out.contains("[DONE]"));
    }

    /**
     * anthropic 上游 → openai 客户端：chunk + finish_reason + usage 帧 + [DONE]。
     */
    @Test
    public void anthropicStreamConvertsToOpenAiChunks() {
        StreamRelay relay = StreamRelay.create(Protocol.OPENAI, Protocol.ANTHROPIC, "public-model");
        String out = new String(relay.accept(ANTHROPIC_STREAM.getBytes(UTF8)), UTF8)
                + new String(relay.finish(), UTF8);

        Assert.assertTrue("首 chunk 要带 role", out.contains("\"role\":\"assistant\""));
        Assert.assertTrue(out.contains("\"object\":\"chat.completion.chunk\""));
        Assert.assertTrue("模型名要换成公开名", out.contains("\"model\":\"public-model\""));
        Assert.assertTrue("文本增量要翻译成 delta.content", out.contains("\"content\":\"hel\""));
        Assert.assertTrue("finish_reason 要在最终 chunk 上", out.contains("\"finish_reason\":\"stop\""));
        Assert.assertTrue("usage 帧要有 choices:[] + usage", out.contains("\"choices\":[]"));
        Assert.assertTrue("usage 要映射成 openai 字段", out.contains("\"prompt_tokens\":3"));
        Assert.assertTrue(out.contains("data: [DONE]"));
        Assert.assertTrue(relay.complete());
        Assert.assertArrayEquals(new long[]{3, 5}, relay.usage());
    }

    /**
     * 同协议 openai：字节透传 + [DONE] 判完成 + usage 归集；截断时补 openai 错误帧。
     */
    @Test
    public void openAiPassthroughDetectsCompletion() {
        StreamRelay relay = StreamRelay.create(Protocol.OPENAI, Protocol.OPENAI, "m");
        String out = new String(relay.accept(OPENAI_STREAM.getBytes(UTF8)), UTF8);
        Assert.assertEquals("透传方向字节必须原样", OPENAI_STREAM, out);
        Assert.assertTrue(relay.complete());
        Assert.assertArrayEquals(new long[]{3, 5}, relay.usage());
        Assert.assertEquals("已完成的流收尾不补帧", 0, relay.finish().length);
    }

    @Test
    public void openAiPassthroughAppendsErrorFrameWhenTruncated() {
        StreamRelay relay = StreamRelay.create(Protocol.OPENAI, Protocol.OPENAI, "m");
        // 截断的流：没有 [DONE]
        relay.accept("data: {\"choices\":[{\"delta\":{\"content\":\"par\"}}]}\n\n".getBytes(UTF8));
        Assert.assertFalse(relay.complete());
        String tail = new String(relay.finish(), UTF8);
        Assert.assertTrue(tail.contains("data: {\"error\""));
        Assert.assertTrue(tail.contains("before [DONE]"));
    }

    /**
     * 同协议 anthropic：透传 + message_stop 判完成 + usage 归集；截断时补 anthropic error 事件。
     */
    @Test
    public void anthropicPassthroughDetectsCompletion() {
        StreamRelay relay = StreamRelay.create(Protocol.ANTHROPIC, Protocol.ANTHROPIC, "m");
        String out = new String(relay.accept(ANTHROPIC_STREAM.getBytes(UTF8)), UTF8);
        Assert.assertEquals("透传方向字节必须原样", ANTHROPIC_STREAM, out);
        Assert.assertTrue(relay.complete());
        Assert.assertArrayEquals("message_start 的 input + message_delta 的 output",
                new long[]{3, 5}, relay.usage());

        StreamRelay truncated = StreamRelay.create(Protocol.ANTHROPIC, Protocol.ANTHROPIC, "m");
        truncated.accept("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"par\"}}\n\n".getBytes(UTF8));
        Assert.assertFalse(truncated.complete());
        String tail = new String(truncated.finish(), UTF8);
        Assert.assertTrue("截断要按客户端协议补 anthropic error 事件", tail.contains("event: error"));
        Assert.assertTrue(tail.contains("before message_stop"));
    }

    /**
     * openai 上游中断（无 [DONE]）→ anthropic 客户端收到 anthropic error 事件。
     */
    @Test
    public void openAiToAnthropicEmitsClientProtocolErrorOnTruncation() {
        StreamRelay relay = StreamRelay.create(Protocol.ANTHROPIC, Protocol.OPENAI, "m");
        relay.accept("data: {\"choices\":[{\"delta\":{\"content\":\"par\"}}]}\n\n".getBytes(UTF8));
        String tail = new String(relay.finish(), UTF8);
        Assert.assertTrue(tail.contains("event: error"));
        Assert.assertFalse("不应该给 anthropic 客户端发 [DONE]", tail.contains("data: [DONE]"));
    }

    /**
     * CRLF 行结束的 SSE 也要能解析。
     */
    @Test
    public void crlfStreamsAreParsed() {
        String crlfStream = OPENAI_STREAM.replace("\n", "\r\n");
        StreamRelay relay = StreamRelay.create(Protocol.ANTHROPIC, Protocol.OPENAI, "m");
        String out = new String(relay.accept(crlfStream.getBytes(UTF8)), UTF8)
                + new String(relay.finish(), UTF8);
        Assert.assertTrue(out.contains("event: message_stop"));
        Assert.assertTrue(relay.complete());
        Assert.assertArrayEquals(new long[]{3, 5}, relay.usage());
    }
}

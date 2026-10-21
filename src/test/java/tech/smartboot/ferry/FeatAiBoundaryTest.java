/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import com.alibaba.fastjson2.JSON;
import org.junit.AfterClass;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import tech.smartboot.feat.ai.FeatAI;
import tech.smartboot.feat.ai.chat.ChatModel;
import tech.smartboot.feat.ai.chat.ChatStreamListener;
import tech.smartboot.feat.ai.chat.entity.ChatResponse;
import tech.smartboot.feat.ai.chat.entity.Message;
import tech.smartboot.feat.core.server.HttpServer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 记录 {@code FeatAI.chatModel} 当前的两条边界，而不是否定它。
 * <p>
 * Ferry 的数据面已经统一走 chatModel（{@code ChatProxy}），网关必须自己补两件事：
 * 响应元数据（id / object / created / model / finish_reason）和流式结尾。这里把"为什么需要补"
 * 钉成可执行事实：等 feat-ai 把 {@code usage} 回填进 {@code ChatResponse}、
 * 或给 {@code ChatStreamListener} 增加带元数据的 chunk 回调，下面的断言会失败——
 * 那时就该回来删掉 {@code ChatProxy} 里的补字段逻辑（见 docs/09 §9.4）。
 */
public class FeatAiBoundaryTest {
    private static final int PORT = 19285;
    private static HttpServer upstream;

    @BeforeClass
    public static void startUpstream() {
        upstream = MockUpstream.start(PORT, "feat-ai-boundary", false);
    }

    @AfterClass
    public static void stopUpstream() {
        if (upstream != null) {
            upstream.shutdown();
        }
    }

    private static String baseUrl() {
        return "http://127.0.0.1:" + PORT + "/v1";
    }

    /**
     * 流式：chatModel 只给出文本增量。
     * <p>
     * mock 上游发了 3 个 content 帧 + 1 个 {@code choices:[]} 的 usage 帧 + {@code [DONE]}。
     * {@code OpenAiProvider#parseStreamResponse} 在 {@code choices} 为空时直接 return，
     * 所以 usage 帧不会进 {@code ChatResponse}——网关因此拿不到流式的 token 用量。
     */
    @Test
    public void chatModelStreamDropsUsageFrame() throws Exception {
        final List<String> chunks = new ArrayList<String>();
        ChatModel model = FeatAI.chatModel(options -> options
                .baseUrl(baseUrl())
                .apiKey("sk-test")
                .model("mock-model"));

        CompletableFuture<ChatResponse> end = model.chatStream("hi", new ChatStreamListener() {
            @Override
            public void onStreamResponse(String content) {
                chunks.add(content);
            }
        });
        ChatResponse response = end.get(10, TimeUnit.SECONDS);

        Assert.assertEquals("文本增量本身是完整的", Arrays.asList("part0", "part1", "part2"), chunks);
        Assert.assertEquals("聚合后的正文正确", "part0part1part2", response.getContent());
        Assert.assertNull("usage 帧被丢弃：chatModel 拿不到 token 用量", response.getUsage());
    }

    /**
     * 非流式：chatModel 产出的对象装不下 OpenAI 响应里的元数据。
     * <p>
     * {@code ChatResponse} 只有 content / reasoning_content / tool_calls / usage 四个语义字段，
     * 没有 id / object / created / model / finish_reason。直连的 OpenAI SDK 会读这些字段，
     * 所以 {@code ChatProxy} 必须按规范补齐，不能把 {@code ChatResponse} 直接序列化出去。
     */
    @Test
    public void chatModelResponseCannotCarryOpenAiMetadata() throws Exception {
        ChatModel model = FeatAI.chatModel(options -> options
                .baseUrl(baseUrl())
                .apiKey("sk-test")
                .model("mock-model"));

        ChatResponse response = model.chat(Collections.singletonList(Message.ofUser("hi")), null)
                .get(10, TimeUnit.SECONDS);
        Map<String, Object> json = JSON.parseObject(JSON.toJSONString(response));

        Assert.assertEquals("ok", response.getContent());
        Assert.assertNull("usage 未回填", response.getUsage());
        Assert.assertFalse("ChatResponse 没有 id 字段", json.containsKey("id"));
        Assert.assertFalse("ChatResponse 没有 finish_reason 字段", json.containsKey("finish_reason"));
        Assert.assertFalse("ChatResponse 没有 object 字段", json.containsKey("object"));
    }
}

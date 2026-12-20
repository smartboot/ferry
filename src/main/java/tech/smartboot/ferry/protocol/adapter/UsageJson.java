/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.protocol.adapter;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import java.nio.charset.Charset;

/**
 * 非流式响应体里的 usage 提取：先在字节里找 {@code "usage"} 再解析——绝大多数响应
 * 一次 indexOf 就排除。流式路径的 usage 提取在 {@link StreamRelay}（逐事件），
 * 这里是整包路径的对应物。
 * <p>
 * 字段名按上游协议取：OpenAI 形状（prompt_tokens / completion_tokens）或
 * Anthropic 形状（input_tokens / output_tokens，input 不含缓存部分，总输入 = 三者相加）。
 */
public final class UsageJson {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final byte[] USAGE_NEEDLE = "\"usage\"".getBytes(UTF8);

    private UsageJson() {
    }

    /**
     * 解析响应体的 usage 四元组 {@code [总输入, 输出, 缓存写入, 缓存读取]}；
     * 响应没有 usage 或解析失败返回 null（不影响转发结果，只是这次没有 token 记录）。
     */
    public static long[] parse(byte[] body) {
        if (body.length == 0 || indexOf(body, USAGE_NEEDLE) < 0) {
            return null;
        }
        JSONObject json;
        try {
            json = JSON.parseObject(new String(body, UTF8));
        } catch (RuntimeException ignored) {
            return null;
        }
        JSONObject usage = json == null ? null : json.getJSONObject("usage");
        if (usage == null) {
            return null;
        }
        // OpenAI 形状（prompt_tokens / completion_tokens / prompt_tokens_details.cached_tokens）
        long[] tokens = StreamRelay.openAiUsageOf(usage);
        if (tokens != null) {
            return tokens;
        }
        // Anthropic 形状：input_tokens 不含缓存部分，总输入 = 三者相加
        Long input = usage.getLong("input_tokens");
        Long output = usage.getLong("output_tokens");
        if (input == null && output == null) {
            return null;
        }
        long[] cache = StreamRelay.anthropicInputUsageOf(usage);
        if (cache == null) {
            cache = new long[]{input == null ? 0 : input, 0, 0};
        }
        return new long[]{cache[0], output == null ? 0 : output, cache[1], cache[2]};
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}

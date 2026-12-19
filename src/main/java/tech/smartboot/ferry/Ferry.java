/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import tech.smartboot.feat.cloud.FeatCloud;
import tech.smartboot.feat.core.server.HttpServer;

/**
 * 启动入口。装配分四块，别混在一起：
 * <ul>
 *   <li>{@code controller.*}：Web 层——全部 {@code @Controller} HTTP 入口（数据面入口
 *       装配 RouterTable/ModelApiHandler 也在其中）与路由注册（Feat Cloud 负责进程、
 *       路由、Bean）；管理台 CRUD 在 {@code controller.api}，观测与实例纳管在
 *       {@code controller.admin}；</li>
 *   <li>{@code config.*}：配置快照与选路决策，纯内存、可裸测；</li>
 *   <li>{@code protocol.*}：入口/上游协议标识与跨协议转换（OpenAI ↔ Anthropic）；</li>
 *   <li>{@code provider.*}：上游连接与转发。</li>
 * </ul>
 * 其余：{@code forward.*} 转发执行、{@code route.*} 纯内存选路、{@code admin.*} 管理面
 * 运行时 Bean（热更新与实例探活）、{@code security.*} 凭证加密/哈希工具、
 * {@code persistence.*} DB 存取、{@code metrics.*} 用量与单价快照。
 * 数据面：OpenAI / Anthropic 双协议入口、模型路由、权重分流、失败降级、
 * JSON / SSE 透传或跨协议转换。治理面（{@code metrics} + {@code /admin}）：
 * 用量统计、访问日志、管理端点与配置热更新。
 * 配置装载已下沉到数据面（路径见 feat.yaml 的 {@code ferry.config}），
 * main 只负责进程级生命周期：起服务、退码语义（配置错误 exit 2）、优雅关停。
 * <p>
 * 报文级调试（原始字节流，含鉴权头）默认关闭，仅 {@code FERRY_DEBUG=1} 或
 * {@code -Dferry.debug=true} 时开启——生产环境严禁开启。
 */
public final class Ferry {
    public static void main(String[] args) {
        HttpServer server = FeatCloud.cloudServer(opt -> opt.setPackages("tech.smartboot.ferry").debug(rawDebugEnabled()));
        server.listen();
    }

    private static boolean rawDebugEnabled() {
        String prop = System.getProperty("ferry.debug");
        if (prop != null) {
            return Boolean.parseBoolean(prop.trim());
        }
        String env = System.getenv("FERRY_DEBUG");
        return env != null && ("1".equals(env.trim()) || "true".equalsIgnoreCase(env.trim()));
    }
}

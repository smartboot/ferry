/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import tech.smartboot.feat.cloud.FeatCloud;
import tech.smartboot.feat.core.server.HttpServer;

/**
 * 启动入口。Web 层按平面分包（Feat Cloud 负责进程、路由、Bean）：
 * <ul>
 *   <li>{@code controller.dataplane}：数据面——通配入口（DataPlaneController）、
 *       路由表装配（RouterTable/ModelApiHandler，模型 API 入口的消费者鉴权与分发）、
 *       模型选路（权重/降级，纯内存）、{@code Forwarder} 转发执行（重试/
 *       响应中继/清理）、配置启动装配（ConfigBootstrap）与 30s 热更新（ConfigRefresher）；</li>
 *   <li>{@code controller.api}：控制面开放接口——五类资源 CRUD、metrics 与
 *       鉴权/网关转发拦截器（Authorization 优先，未传回落会话）；</li>
 *   <li>{@code controller.admin}：治理面——观测与实例纳管端点（仅登录会话），
 *       含实例探活与纳管转发的 GatewayProber（后台生命周期 Bean）；</li>
 *   <li>{@code controller} 根：跨平面的登录会话端点（AuthController）。</li>
 * </ul>
 * 数据面核心（{@code controller.dataplane}）：{@code ModelApiHandler} 模型选路
 * （权重/降级）+ {@code Forwarder} 候选执行（透传/跨协议转换）、{@code ConfigRefresher} 每 30s
 * 轮询 DB 指纹驱动配置换代（启动装配在同一包的 {@code ConfigBootstrap}）、
 * {@code config.*} 配置快照与装载校验（纯内存、可裸测，不依赖持久层）、
 * {@code protocol.*} 入口/上游协议标识与跨协议转换（OpenAI ↔ Anthropic）、
 * {@code provider.*} 上游连接与转发。
 * 其余：{@code security.*} 凭证加密/哈希与管理密钥比对、{@code persistence.*} DB 存取、
 * {@code metrics.*} 用量与单价快照。
 * 数据面能力：OpenAI / Anthropic 双协议入口、模型路由、权重分流、失败降级、
 * JSON / SSE 透传或跨协议转换。治理面（{@code metrics} + {@code /admin}）：
 * 用量统计、访问日志、管理端点与配置热更新。
 * 配置装载已下沉到数据面（ConfigBootstrap 从 DB 装载，种子与管理密钥来自
 * feat.yaml 的 ferry 段——全项目单一配置文件），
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

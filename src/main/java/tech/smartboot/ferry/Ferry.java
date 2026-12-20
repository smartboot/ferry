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
 *   <li>{@code controller.dataplane}：数据面——{@code DataPlaneController} 承担通配入口、
 *       路由表持有/换代、模型 API 入口的消费者鉴权与分发、模型选路（权重/降级，纯内存）
 *       与上游转发（候选重试切换、流式/缓冲中继与跨协议接线、响应回写、终态记账、连接/
 *       进程级取消）；provider 的连接与配置按名称经 {@code service.upstreamService} 解析；
 *       配置中心（ConfigCenter：启动装配 + 30s 热更新，业务配置的唯一装载者与持有者）；</li>
 *   <li>{@code service}：上游服务——{@code UpstreamService} 按 provider 名称解析当前生效的
 *       上游连接与配置（就绪检查/连接获取）；转发状态机与单请求状态（{@code ForwardContext}）
 *       留在 {@code controller.dataplane}，不随服务下沉；</li>
 *   <li>{@code controller.api}：控制面开放接口——五类资源 CRUD、metrics 与
 *       鉴权/网关转发拦截器（Authorization 优先，未传回落会话）；</li>
 *   <li>{@code controller.admin}：治理面——观测与实例纳管端点（仅登录会话），
 *       含实例探活与纳管转发的 GatewayProber（后台生命周期 Bean）；</li>
 *   <li>{@code controller} 根：跨平面的登录会话端点（AuthController）。</li>
 * </ul>
 * 数据面核心：{@code DataPlaneController}（{@code controller.dataplane}，入口+选路+上游转发
 * 执行：透传/跨协议转换+响应回写+记账）、{@code UpstreamService}（{@code service}，按 provider
 * 名解析配置/连接）、
 * {@code ConfigCenter} 业务配置的装载/持有/30s 轮询换代（启动装配与热更新同一入口）、
 * {@code config.*} 配置快照与装载校验（纯内存、可裸测，不依赖持久层）、
 * {@code protocol.*} 入口/上游协议标识与跨协议转换（OpenAI ↔ Anthropic）、
 * {@code upstream.*} Feat HttpClient 实例映射与生命周期协调。
 * 其余：{@code security.*} 凭证加密/哈希与管理密钥比对、{@code persistence.*} DB 存取、
 * {@code metrics.*} 用量与单价快照。
 * 数据面能力：OpenAI / Anthropic 双协议入口、模型路由、权重分流、失败降级、
 * JSON / SSE 透传或跨协议转换。治理面（{@code metrics} + {@code /admin}）：
 * 用量统计、访问日志、管理端点与配置热更新。
 * 配置装载已下沉到数据面（ConfigCenter 从 DB 装载，种子与管理密钥来自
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

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.server;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.server.proxy.ChatProxy;

/**
 * 数据面只有一个入口：{@code /*} 返回 {@link RouterHandler}。
 * <p>
 * 之前 {@code GET /v1/models} 是控制器里的普通方法，但模型列表是**按模型 API 入口**变化的
 * （base-path 各自暴露自己的模型），精确路由没法表达，所以也并进了数据面——
 * {@link ChatProxy} 里按 base-path 命中入口后再列模型。
 */
@Controller
public class GatewayController {

    @Autowired
    private ChatProxy chatProxy;

    /**
     * 数据面入口。无参、返回单例：这是 Feat 2.4.3 对"返回 RouterHandler 的控制器方法"的硬约束
     * （注册阶段只执行一次，所有连接共享同一个实例）。
     */
    @RequestMapping("/*")
    public RouterHandler dataPlane() {
        return new ChatRoute(chatProxy);
    }
}

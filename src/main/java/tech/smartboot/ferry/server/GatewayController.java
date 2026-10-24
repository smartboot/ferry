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

/**
 * 数据面入口：{@code /*} 返回注入的 {@link ModelRouterHandler} Bean（Feat 2.4.3 对
 * "返回 RouterHandler 的控制器方法"的硬约束：无参 + 单例）。
 * <p>
 * 之前 {@code GET /v1/models} 是控制器里的普通方法，但模型列表是**按模型 API 入口**变化的
 * （base-path 各自暴露自己的模型），精确路由没法表达，所以由数据面自己分发。
 */
@Controller
public class GatewayController {

    @Autowired
    private ModelRouterHandler modelRouterHandler;

    /**
     * 数据面入口：返回注入的 RouterHandler 单例。注册阶段只执行一次，所有连接共享。
     */
    @RequestMapping("/*")
    public RouterHandler dataPlane() {
        return modelRouterHandler;
    }
}

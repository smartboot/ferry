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
 * 数据面只剩一个入口声明：{@code /*} 返回注入的 {@link ChatRoute} Bean。
 * <p>
 * 数据面对象链的组装在 {@link ChatRoute} 自己身上（类级 {@code @Bean} + {@code @PostConstruct}），
 * 控制器不再承担装配——它的职责只有"把入口挂到路由上"。
 * <p>
 * 之前 {@code GET /v1/models} 是控制器里的普通方法，但模型列表是**按模型 API 入口**变化的
 * （base-path 各自暴露自己的模型），精确路由没法表达，所以也并进了数据面——
 * {@code ChatProxy} 里按 base-path 命中入口后再列模型。
 */
@Controller
public class GatewayController {

    @Autowired
    private ChatRoute chatRoute;

    /**
     * 数据面入口：返回注入的 RouterHandler 单例。Feat 2.4.3 对"返回 RouterHandler 的
     * 控制器方法"的硬约束：无参 + 单例（注册阶段只执行一次，所有连接共享）。
     */
    @RequestMapping("/*")
    public RouterHandler dataPlane() {
        return chatRoute;
    }
}

/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.server;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.core.config.ConfigStore;
import tech.smartboot.ferry.server.proxy.ChatProxy;

/**
 * 对外只有两条路由，差别在于"需不需要知道连接什么时候断"：
 * <ul>
 *   <li>{@link #models()}：普通请求-响应，直接返回字符串，框架负责写出；</li>
 *   <li>{@link #dataPlane()}：返回 {@link RouterHandler}，框架把返回值注册成路由处理器，
 *       {@code onClose} 才会回到我们手里。Feat 2.4.3 起原生支持，无需再手工 {@code router.route}。</li>
 * </ul>
 * 精确路由优先于 {@code /*}：{@code NodePath.match} 先查 exactPaths，再查 patternPaths。
 */
@Controller
public class GatewayController {

    /**
     * 按字段名注入，key 与 {@code CloudOptions#registerBean} 注册时一致。
     */
    @Autowired
    private ConfigStore configStore;

    @Autowired
    private ChatProxy chatProxy;

    /**
     * {@code GET /v1/models}：只暴露"业务侧能认的模型名"——上游真实模型 + 路由里声明的别名，
     * 不透出 provider 清单。
     * <p>
     * 形参写 {@link HttpRequest} 是让编译期生成的处理器把它传进来：控制器方法返回 String 时
     * 框架只负责写 body，Content-Type 得自己设，否则默认是 text/html，SDK 解析会出问题。
     */
    @RequestMapping(value = "/v1/models", method = RequestMethod.GET)
    public String models(HttpRequest request) {
        request.getResponse().setHeader("Content-Type", "application/json;charset=utf-8");
        return configStore.current().modelsJson();
    }

    /**
     * 数据面入口。无参、返回单例：这是 Feat 2.4.3 对"返回 RouterHandler 的控制器方法"的硬约束
     * （注册阶段只执行一次，所有连接共享同一个实例）。
     */
    @RequestMapping("/*")
    public RouterHandler dataPlane() {
        return new ChatRoute(chatProxy);
    }
}

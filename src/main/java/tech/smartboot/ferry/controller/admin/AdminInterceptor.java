/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.admin;

import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.InterceptorMapping;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.router.Interceptor;
import tech.smartboot.ferry.security.AdminAuth;

import java.io.IOException;
import java.nio.charset.Charset;

/**
 * {@code /admin} 面的会话守卫（路由级拦截器，随 {@code controller.admin} 包就近声明）。
 * <p>
 * 鉴权语义：<b>必须持有登录会话</b>——Bearer 管理密钥不放行（泄漏的管理密钥换不到
 * 任何 {@code /admin} 数据）。服务间纳管通道（GatewayProber 探活）不走 Bearer 直连，
 * 而是先用管理密钥调远端 {@code POST /login} 换会话 Cookie 再访问。
 * <p>
 * 守卫不拦截：{@code /login}、{@code /logout}、{@code /healthz}、{@code /readyz}、
 * 数据面与静态资源（模式不覆盖）。
 */
@Controller
public class AdminInterceptor {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    /**
     * {@code /admin} 与 {@code /admin/*} 全部要求登录会话；无会话 401（JSON 错误体，
     * 前端 request() 解析后统一退出到登录界面）。
     */
    @InterceptorMapping({"/admin", "/admin/*"})
    public Interceptor adminGuard() {
        return (context, future, chain) -> {
            if (context.session().get(AdminAuth.SESSION_ADMIN) != null) {
                chain.proceed(context, future);
                return;
            }
            // 401 短路：不 proceed——Router 在拦截器返回后完成请求 Future
            byte[] bytes = "{\"message\":\"未登录或会话已过期\"}".getBytes(UTF8);
            context.Response.setHttpStatus(HttpStatus.UNAUTHORIZED);
            context.Response.setHeader("Content-Type", "application/json");
            context.Response.setContentLength(bytes.length);
            context.Response.write(bytes);
        };
    }
}

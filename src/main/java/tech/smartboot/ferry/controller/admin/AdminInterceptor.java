/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.admin;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.InterceptorMapping;
import tech.smartboot.feat.core.common.HeaderName;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.server.Session;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.Interceptor;
import tech.smartboot.ferry.controller.dataplane.ConfigCenter;
import tech.smartboot.ferry.security.AdminAuth;
import tech.smartboot.ferry.service.AdminUserService;

import java.io.IOException;
import java.nio.charset.Charset;

/**
 * {@code /admin} 面的守卫（路由级拦截器，随 {@code controller.admin} 包就近声明）。
 * <p>
 * 鉴权语义（与 {@code /api/v1} 面一致）：
 * <ul>
 *   <li><b>带了 {@code Authorization} 头</b>：只认服务令牌
 *       （{@code ferry.admin.api-keys} 之一，Bearer），无效即 401（不回落会话）。
 *       网关纳管探活（GatewayProber）走这条通道。</li>
 *   <li><b>未带 {@code Authorization} 头</b>：认登录会话（管理员账户用户名 + 密码登录），
 *       且账户仍启用、密码未变更（停用/删除/改密后旧会话自动失效）。</li>
 * </ul>
 * 守卫不拦截：{@code /login}、{@code /logout}、{@code /healthz}、{@code /readyz}、
 * 数据面（模式不覆盖）。
 */
@Controller
public class AdminInterceptor {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    @Autowired
    private ConfigCenter configCenter;
    @Autowired
    private AdminUserService adminUserService;

    /**
     * {@code /admin} 与 {@code /admin/*} 全部要求有效服务令牌或登录会话；否则 401
     * （JSON 错误体，前端 request() 解析后统一退出到登录界面）。
     */
    @InterceptorMapping({"/admin", "/admin/*"})
    public Interceptor adminGuard() {
        return (context, future, chain) -> {
            if (authorized(context)) {
                chain.proceed(context, future);
                return;
            }
            unauthorized(context);
        };
    }

    private boolean authorized(Context context) throws IOException {
        String token = AdminAuth.bearer(context.Request.getHeader(HeaderName.AUTHORIZATION));
        if (!token.isEmpty()) {
            // 带了 Authorization：只认服务令牌，不回落会话（无效即拒）
            return AdminAuth.keyMatches(configCenter.current().admin(), token);
        }
        Session session = context.session();
        return adminUserService.validateSession(session.get(AdminAuth.SESSION_ADMIN),
                session.get(AdminAuth.SESSION_PASSWORD_TAG)) != null;
    }

    /**
     * 401 短路：JSON 错误体。不 proceed——Router 在拦截器返回后完成请求 Future。
     */
    private static void unauthorized(Context context) throws IOException {
        byte[] bytes = "{\"message\":\"未登录或会话已过期\"}".getBytes(UTF8);
        context.Response.setHttpStatus(HttpStatus.UNAUTHORIZED);
        context.Response.setHeader("Content-Type", "application/json");
        context.Response.setContentLength(bytes.length);
        context.Response.write(bytes);
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setConfigCenter(ConfigCenter configCenter) {
        this.configCenter = configCenter;
    }

    public void setAdminUserService(AdminUserService adminUserService) {
        this.adminUserService = adminUserService;
    }
}

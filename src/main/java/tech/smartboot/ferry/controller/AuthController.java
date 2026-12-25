/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.feat.router.Context;
import tech.smartboot.ferry.persistence.entity.AdminUserDO;
import tech.smartboot.ferry.security.AdminAuth;
import tech.smartboot.ferry.service.AdminUserService;

/**
 * 登录会话端点（{@code POST /login} / {@code POST /logout} / {@code GET /admin/me}）。
 * 管理面的鉴权拦截器已分包就近声明：{@code /admin} 面在
 * {@link tech.smartboot.ferry.controller.admin.AdminInterceptor}，
 * {@code /api/v1} 面与网关作用域转发在
 * {@link tech.smartboot.ferry.controller.api.ApiInterceptor}——服务令牌比对口径
 * 共用 {@link AdminAuth}。
 * <p>
 * <b>会话模型</b>：浏览器用管理员账户（{@code admin_users} 表，用户名 + 密码哈希）在
 * {@code POST /login} 换取服务端会话（Feat 框架 Router 自带的
 * {@code LocalSessionManager}，Cookie {@code FEAT_SESSION} HttpOnly，空闲超时
 * feat.yaml {@code server.session.timeout}），此后请求凭 Cookie 访问。会话里记录
 * 用户名与密码哈希标记：账户被停用/删除或密码被修改后，旧会话在下次请求时自动失效。
 * 无会话且无有效服务令牌的请求一律 401（JSON 错误体），前端收到后退出到登录界面。
 * <p>
 * 脚本/纳管调用不走登录：{@code Authorization: Bearer <ferry.admin.api-keys 中的服务令牌>}
 * 直接访问 {@code /api/v1} 与 {@code /admin}。
 * <p>
 * 会话存进程内存：重启后失效需重新登录（多实例不共享；需要时 feat 提供 Redis
 * session）。登录无速率限制（限流能力已整体移除，与管理面现状一致）。
 */
@Controller
public class AuthController {

    @Autowired
    private AdminUserService adminUserService;

    /**
     * {@code POST /login}（JSON body {@code {"username": "...", "password": "..."}}）：
     * 校验管理员账户，通过则创建会话并写入用户名与密码哈希标记（此刻框架下发
     * FEAT_SESSION Cookie）。用户名不存在、账户停用、密码错误统一返回 401
     * （不区分原因，避免枚举用户名）。
     * <p>
     * 用 {@code Context} 参数而非 {@code Session} 参数：Session 参数在进入方法前
     * 就会创建会话并下发 Cookie——校验失败也会留下一个空会话；这里校验通过后才
     * {@code ctx.session()} 创建。
     */
    @RequestMapping(value = "/login", method = RequestMethod.POST)
    public JSONObject login(Context ctx, JSONObject body) {
        String username = body == null ? null : body.getString("username");
        String password = body == null ? null : body.getString("password");
        AdminUserDO user = adminUserService.authenticate(username, password);
        if (user == null) {
            throw new HttpException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }
        // 校验通过：此刻才创建会话（Set-Cookie 由框架在创建时刻下发）
        ctx.session().put(AdminAuth.SESSION_ADMIN, user.getUsername());
        ctx.session().put(AdminAuth.SESSION_PASSWORD_TAG, user.getPasswordHash());
        JSONObject json = new JSONObject();
        json.put("success", true);
        json.put("username", user.getUsername());
        json.put("displayName", user.getDisplayName());
        return json;
    }

    /**
     * {@code POST /logout}：使当前会话失效（服务端移除；浏览器 Cookie 按 Max-Age
     * 自然过期）。无会话时为幂等空操作。
     */
    @RequestMapping(value = "/logout", method = RequestMethod.POST)
    public JSONObject logout(Context ctx) {
        ctx.session().invalidate();
        JSONObject json = new JSONObject();
        json.put("success", true);
        return json;
    }

    /**
     * {@code GET /admin/me}：当前登录账户（管理台展示用）。仅会话登录可读——
     * Bearer 服务令牌调用没有会话身份，返回 401。
     */
    @RequestMapping(value = "/admin/me", method = RequestMethod.GET)
    public JSONObject me(Context ctx) {
        AdminUserDO user = adminUserService.findByUsername(ctx.session().get(AdminAuth.SESSION_ADMIN));
        if (user == null) {
            throw new HttpException(HttpStatus.UNAUTHORIZED, "未登录或会话已过期");
        }
        JSONObject json = new JSONObject();
        json.put("username", user.getUsername());
        json.put("displayName", user.getDisplayName());
        return json;
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setAdminUserService(AdminUserService adminUserService) {
        this.adminUserService = adminUserService;
    }
}

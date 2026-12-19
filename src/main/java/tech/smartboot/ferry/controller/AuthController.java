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
import tech.smartboot.ferry.controller.dataplane.ConfigCenter;
import tech.smartboot.ferry.security.AdminAuth;

/**
 * 登录会话端点（{@code POST /login} / {@code POST /logout}）。管理面的鉴权拦截器
 * 已分包就近声明：{@code /admin} 面（仅会话）在
 * {@link tech.smartboot.ferry.controller.admin.AdminInterceptor}，
 * {@code /api/v1} 面（Authorization 优先、未传回落会话）与网关作用域转发在
 * {@link tech.smartboot.ferry.controller.api.ApiInterceptor}——密钥比对口径
 * 三方共用 {@link AdminAuth}。
 * <p>
 * <b>会话模型</b>：浏览器用 feat.yaml {@code ferry.admin.api-keys} 中的管理密钥在
 * {@code POST /login} 换取服务端会话（Feat 框架 Router 自带的
 * {@code LocalSessionManager}，Cookie {@code FEAT_SESSION} HttpOnly，空闲超时
 * feat.yaml {@code server.session.timeout}），此后请求凭 Cookie 访问；管理密钥
 * 不再落浏览器 localStorage。无会话且无有效凭证的请求一律 401（JSON 错误体），
 * 前端收到后退出到登录界面。
 * <p>
 * 会话存进程内存：重启后失效需重新登录（多实例不共享；需要时 feat 提供 Redis
 * session）。登录无速率限制（限流能力已整体移除，与管理面现状一致）。
 */
@Controller
public class AuthController {

    /** 管理密钥所在的配置快照（admin 段）从配置中心读 */
    @Autowired
    private ConfigCenter configCenter;

    /**
     * {@code POST /login}（JSON body {@code {"key": "..."}}）：校验管理密钥，
     * 通过则创建会话并打登录标记（此刻框架下发 FEAT_SESSION Cookie）。
     * <p>
     * 用 {@code Context} 参数而非 {@code Session} 参数：Session 参数在进入方法前
     * 就会创建会话并下发 Cookie——校验失败也会留下一个空会话；这里校验通过后才
     * {@code ctx.session()} 创建。
     */
    @RequestMapping(value = "/login", method = RequestMethod.POST)
    public JSONObject login(Context ctx, JSONObject body) {
        String key = body == null ? null : body.getString("key");
        if (key == null || key.trim().isEmpty()
                || !AdminAuth.keyMatches(configCenter.current().admin(), key)) {
            throw new HttpException(HttpStatus.UNAUTHORIZED, "管理密钥错误或管理面未启用");
        }
        // 常量时间比对通过：此刻才创建会话（Set-Cookie 由框架在创建时刻下发）
        ctx.session().put(AdminAuth.SESSION_ADMIN, "1");
        JSONObject json = new JSONObject();
        json.put("success", true);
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

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setConfigCenter(ConfigCenter configCenter) {
        this.configCenter = configCenter;
    }
}

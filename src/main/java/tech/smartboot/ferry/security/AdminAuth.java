/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.security;

import tech.smartboot.ferry.config.AdminConfig;

import java.nio.charset.Charset;
import java.security.MessageDigest;

/**
 * 管理面共享鉴权口径（登录、{@code /admin} 守卫、{@code /api/v1} 守卫三方共用）。
 * <p>
 * 两条互不替代的通道：
 * <ul>
 *   <li><b>浏览器登录</b>：管理员账户（{@code admin_users}）用户名 + 密码换取服务端会话，
 *       会话里写 {@link #SESSION_ADMIN}（用户名）与 {@link #SESSION_PASSWORD_TAG}
 *       （密码哈希标记，密码变更后旧会话失效）。</li>
 *   <li><b>服务令牌</b>：{@code Authorization: Bearer <ferry.admin.api-keys 之一>}，
 *       供脚本与网关纳管调用，{@link #keyMatches} 常量时间比对。</li>
 * </ul>
 * 纯静态工具：不依赖 feat 框架（守卫类各自写 401 响应，会话标记常量在此共享）。
 */
public final class AdminAuth {

    /** 会话里的登录用户名（会话存在且校验通过即视为已登录）。 */
    public static final String SESSION_ADMIN = "admin";
    /** 会话里的密码哈希标记：与库中密码哈希不一致（改密/重置）时旧会话自动失效。 */
    public static final String SESSION_PASSWORD_TAG = "adminPwd";

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private AdminAuth() {
    }

    /**
     * 服务令牌比对：常量时间比较（与令牌数同量级的比较，无计时泄露）。
     * 守卫（Bearer）使用；浏览器登录不走这里。
     */
    public static boolean keyMatches(AdminConfig admin, String token) {
        if (admin == null || !admin.enabled() || token == null) {
            return false;
        }
        byte[] supplied = token.getBytes(UTF8);
        for (String key : admin.apiKeys()) {
            if (MessageDigest.isEqual(key.getBytes(UTF8), supplied)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从 Authorization 头取 Bearer 令牌（非 Bearer 形态按原文处理——与既有守卫口径
     * 一致）。无头或空白返回空串。
     */
    public static String bearer(String authorization) {
        if (authorization == null) {
            return "";
        }
        String v = authorization.trim();
        if (v.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return v.substring(7).trim();
        }
        return v;
    }
}

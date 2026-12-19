/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.security;

import tech.smartboot.ferry.config.AdminConfig;

import java.nio.charset.Charset;
import java.security.MessageDigest;

/**
 * 管理密钥的共享鉴权口径（登录、{@code /admin} 守卫、{@code /api/v1} 守卫三方共用，
 * 保证任何一把管理密钥在任何入口的判定结果一致）。
 * <p>
 * 纯静态工具：不依赖 feat 框架（守卫类各自写 401 响应，会话标记常量在此共享）。
 */
public final class AdminAuth {

    /** 会话里的登录标记（会话存在即视为已登录，标记为将来非管理员会话预留判别）。 */
    public static final String SESSION_ADMIN = "admin";

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private AdminAuth() {
    }

    /**
     * 密钥比对：常量时间比较（与管理面密钥数同量级的比较，无计时泄露）。
     * 登录（body 里的密钥）与守卫（Bearer）共用同一把钥匙。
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

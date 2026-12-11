/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.admin;

import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.interceptor.InvocationContext;
import tech.smartboot.feat.cloud.interceptor.MethodInterceptor;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.feat.router.Context;
import tech.smartboot.ferry.config.AdminConfig;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.nio.charset.Charset;
import java.security.MessageDigest;

/**
 * 管理面鉴权拦截器（类级绑定在 {@link AdminController} 与 {@code /api/v1/*} 各 CRUD
 * Controller 上——见 {@link AdminSecured}）。
 * <p>
 * 拦截器本身是 Bean，可注入 {@link ProviderRegistry}——密钥比对所需的当前配置快照
 * 直接来自注入（请求期读，热更新换代后新 admin key 立即生效，无快照陈旧问题）。
 * <p>
 * 鉴权失败抛 {@link HttpException}(404)——不区分"key 错"与"没配 key"，对外都是 404，
 * 管理面存在性不外泄。参数里没有 Context 的方法（启动期注册 RouterHandler 的调用）
 * 直接放行：那些方法的鉴权由各自的 handler 自行裁决或本就是公开静态页。
 */
@Bean("adminAuthInterceptor")
public class AdminAuthInterceptor implements MethodInterceptor {
    private static final Charset UTF8 = Charset.forName("UTF-8");

    @Autowired
    private ProviderRegistry providerRegistry;

    @Override
    public Object intercept(InvocationContext context) throws Exception {
        if (context.getTarget() instanceof AdminSecured) {
            for (Object param : context.getParameters()) {
                if (param instanceof Context) {
                    if (!authorized(((Context) param).Request)) {
                        throw new HttpException(HttpStatus.NOT_FOUND, "not found");
                    }
                    break;
                }
            }
        }
        return context.proceed();
    }

    /**
     * admin key 校验：常量时间比较（与管理面密钥数同量级的比较，无计时泄露）。
     * 管理面未启用直接 false（fail-closed）。
     */
    private boolean authorized(tech.smartboot.feat.core.server.HttpRequest request) {
        AdminConfig admin = providerRegistry.config().admin();
        if (!admin.enabled()) {
            return false;
        }
        String token = bearer(request.getHeader("Authorization"));
        byte[] supplied = token.getBytes(UTF8);
        for (String key : admin.apiKeys()) {
            if (MessageDigest.isEqual(key.getBytes(UTF8), supplied)) {
                return true;
            }
        }
        return false;
    }

    private static String bearer(String authorization) {
        if (authorization == null) {
            return "";
        }
        String v = authorization.trim();
        if (v.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return v.substring(7).trim();
        }
        return v;
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setProviderRegistry(ProviderRegistry providerRegistry) {
        this.providerRegistry = providerRegistry;
    }
}

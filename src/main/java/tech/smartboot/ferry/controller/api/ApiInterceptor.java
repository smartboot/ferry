/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.api;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.InterceptorMapping;
import tech.smartboot.feat.core.common.HeaderName;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.Interceptor;
import tech.smartboot.ferry.controller.admin.GatewayProber;
import tech.smartboot.ferry.controller.dataplane.ConfigCenter;
import tech.smartboot.ferry.security.AdminAuth;
import tech.smartboot.ferry.service.AdminUserService;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.Map;

/**
 * {@code /api/v1} 面的守卫与网关作用域转发（两个路由级拦截器，随 {@code controller.api}
 * 包就近声明）。
 * <p>
 * 鉴权语义（按用户口径）：<b>优先看 {@code Authorization}</b>——请求头带 Authorization
 * （非空）时必须是有效服务令牌（{@code ferry.admin.api-keys} 之一），否则 401（不回落会话）；
 * <b>未传该值时再看会话</b>，管理员账户登录会话有效（账户启用、密码未变更）则放行。
 * 服务间调用（脚本/其他网关的纳管转发）走 Bearer，浏览器管理台不带头走会话。
 * <p>
 * <b>链序契约（本类内 {@link #apiGuard()} 必须先于 {@link #gatewayRelay()} 声明）</b>：
 * 拦截器链顺序 = {@code router.addInterceptors} 注册顺序，同类内按方法声明顺序生成。
 * 若转发拦截器先执行，未登录请求只要带上查询串 {@code gatewayId} 就会被整请求转发
 * （转发时由本服务注入远端 admin key），远端必然鉴权通过——管理面被绕开。守卫在前
 * 即可杜绝：先验密钥/会话，再允许转发。
 */
@Controller
public class ApiInterceptor {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 管理面服务令牌配置（admin 段）从配置中心读 */
    @Autowired
    private ConfigCenter configCenter;
    @Autowired
    private GatewayProber gatewayProber;
    @Autowired
    private AdminUserService adminUserService;

    /**
     * {@code /api/v1} 与 {@code /api/v1/*} 的鉴权：Authorization 优先、未传回落会话。
     * <p>
     * 必须声明在 {@link #gatewayRelay()} 之前（链序契约见类注释）。
     */
    @InterceptorMapping({"/api/v1", "/api/v1/*"})
    public Interceptor apiGuard() {
        return (context, future, chain) -> {
            HttpRequest request = context.Request;
            String token = AdminAuth.bearer(request.getHeader(HeaderName.AUTHORIZATION));
            if (!token.isEmpty()) {
                // 带了 Authorization：只认服务令牌，不回落会话（无效即拒）
                if (AdminAuth.keyMatches(configCenter.current().admin(), token)) {
                    chain.proceed(context, future);
                } else {
                    unauthorized(context);
                }
                return;
            }
            // 未传 Authorization：回落登录会话（账户仍启用且密码未变更）
            if (adminUserService.validateSession(context.session().get(AdminAuth.SESSION_ADMIN),
                    context.session().get(AdminAuth.SESSION_PASSWORD_TAG)) != null) {
                chain.proceed(context, future);
                return;
            }
            unauthorized(context);
        };
    }

    /**
     * 网关作用域转发的路由级拦截器（逻辑不变）：请求查询串带 {@code gatewayId} 时，
     * 把<b>整个请求</b>（方法 + 路径 + 其余查询参数 + JSON body）原样转发到该网关的同名
     * API，远端 200 响应写回客户端；不带 gatewayId 时 {@code chain.proceed()} 进本地
     * Controller——资源方法对转发零感知。
     * <p>
     * 路径白名单即 {@code @InterceptorMapping} 的模式集（与前端 RELAYABLE_PREFIXES 同口径，
     * 五类资源及其子路径）。本地路径不读 body（流一次性）；转发路径独占消费 body，之后不
     * proceed，本地 handler 不会执行。转发是同步阻塞调用（最长 30s）。转发异常抛
     * {@code HttpException}，由框架统一渲染错误页（404 实例不存在 / 502 不可达 / 远端
     * 业务错误按原状态码透传——见 {@link GatewayProber#relayJson}）。
     */
    @InterceptorMapping({
            "/api/v1/providers", "/api/v1/providers/*",
            "/api/v1/models", "/api/v1/models/*",
            "/api/v1/model-apis", "/api/v1/model-apis/*",
            "/api/v1/api-keys", "/api/v1/api-keys/*",
            "/api/v1/model-prices", "/api/v1/model-prices/*",
    })
    public Interceptor gatewayRelay() {
        return (context, future, chain) -> {
            HttpRequest request = context.Request;
            String gatewayIdText = queryValue(request, "gatewayId");
            if (gatewayIdText == null || gatewayIdText.isEmpty()) {
                chain.proceed(context, future);
                return;
            }
            long gatewayId;
            try {
                gatewayId = Long.parseLong(gatewayIdText.trim());
            } catch (NumberFormatException e) {
                throw new HttpException(HttpStatus.BAD_REQUEST,
                        "gatewayId 必须是网关实例 id: " + gatewayIdText);
            }
            JSONObject json = gatewayProber.relayJson(gatewayId, request.getMethod(),
                    targetPath(request), readBody(request));
            byte[] bytes = json == null ? "null".getBytes(UTF8) : json.toString().getBytes(UTF8);
            context.Response.setHttpStatus(200, "OK");
            context.Response.setHeader("Content-Type", "application/json");
            context.Response.setContentLength(bytes.length);
            context.Response.write(bytes);
            // 不 proceed：本地 handler 不执行；Router 在拦截器返回后完成请求 Future
        };
    }

    // ------------------------------------------------------------------ 鉴权与 401 响应

    /**
     * 401 短路：JSON 错误体（前端 request() 解析 message 后统一退出到登录界面）。
     * 不 proceed——Router 在拦截器返回后完成请求 Future。
     */
    private static void unauthorized(Context context) throws IOException {
        byte[] bytes = "{\"message\":\"未授权或未登录\"}".getBytes(UTF8);
        context.Response.setHttpStatus(HttpStatus.UNAUTHORIZED);
        context.Response.setHeader("Content-Type", "application/json");
        context.Response.setContentLength(bytes.length);
        context.Response.write(bytes);
    }

    // ------------------------------------------------------------------ 转发辅助

    /**
     * 重建转发目标：原路径 + 除 gatewayId 外的查询参数（值 URL 编码）。
     * 不直接透传原始查询串——gatewayId 必须剥掉，远端方法收到它会再次转发成递归。
     */
    private static String targetPath(HttpRequest request) {
        Map<String, String[]> parameters = request.getParameters();
        StringBuilder path = new StringBuilder(request.getRequestURI());
        String sep = "?";
        for (Map.Entry<String, String[]> entry : parameters.entrySet()) {
            if ("gatewayId".equals(entry.getKey())) {
                continue;
            }
            for (String value : entry.getValue()) {
                path.append(sep).append(entry.getKey()).append('=').append(urlEncode(value));
                sep = "&";
            }
        }
        return path.toString();
    }

    /**
     * 查询串单值（多值取第一个）。
     */
    private static String queryValue(HttpRequest request, String name) {
        String[] values = request.getParameters().get(name);
        return values == null || values.length == 0 ? null : values[0];
    }

    /**
     * 读取完整 JSON body（无 body / 非 JSON 返回 null）。只在转发路径调用——
     * 流一次性，读完即消费，本地路径由 {@code chain.proceed} 前的早返回保证不受影响。
     */
    private static JSONObject readBody(HttpRequest request) throws IOException {
        String contentType = request.getContentType();
        if (request.getContentLength() <= 0 || contentType == null
                || !contentType.startsWith("application/json")) {
            return null;
        }
        InputStream in = request.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
        return JSON.parseObject(out.toByteArray());
    }

    /**
     * Java 8 口径的 URL 编码：form 编码的 + 换回 %20。
     */
    private static String urlEncode(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setConfigCenter(ConfigCenter configCenter) {
        this.configCenter = configCenter;
    }

    public void setGatewayProber(GatewayProber gatewayProber) {
        this.gatewayProber = gatewayProber;
    }

    public void setAdminUserService(AdminUserService adminUserService) {
        this.adminUserService = adminUserService;
    }
}

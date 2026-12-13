/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.security;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.InterceptorMapping;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.Interceptor;
import tech.smartboot.ferry.config.AdminConfig;
import tech.smartboot.ferry.instance.GatewayProber;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 管理台访问边界：登录会话 + 网关作用域转发（两个路由级拦截器 + 登录端点，均以
 * {@code @InterceptorMapping} 声明式注册）。
 * <p>
 * <b>接口分界（公开 OpenAPI 面 vs 管理台专属面）</b>：
 * <ul>
 *   <li><b>公开面</b>（契约稳定，供脚本/Prometheus/其他管理台）：五类资源
 *       {@code /api/v1/*}（含 {@code ?gatewayId=} 转发协议）、{@code /admin/status}、
 *       {@code /admin/reload}、{@code /admin/metrics}、{@code GET /openapi.json}、
 *       healthz/readyz——Bearer 管理密钥或会话双通道。</li>
 *   <li><b>管理台专属面</b>（浏览器专用，可随管理台演化自由调整，不进 OpenAPI 文档）：
 *       {@code /login}、{@code /logout}、{@code /admin/usage|config|logs}、
 *       {@code /admin/gateway-instances*}——<b>仅会话</b>，Bearer 不放行（泄漏的
 *       管理密钥换不到这些页面数据）。</li>
 * </ul>
 * <p>
 * <b>会话模型</b>：浏览器用 ferry.yaml {@code admin.api-keys} 中的管理密钥在
 * {@code POST /login} 换取服务端会话（Feat 框架 Router 自带的
 * {@code LocalSessionManager}，Cookie {@code FEAT_SESSION} HttpOnly，空闲超时
 * feat.yaml {@code server.session.timeout}），此后请求凭 Cookie 访问；管理密钥
 * 不再落浏览器 localStorage。无会话且无有效 Bearer 的请求一律 401（JSON 错误体），
 * 前端收到后退出到登录界面。服务间调用（{@link GatewayProber} 探活 / 远程 reload /
 * 转发）继续走 {@code Authorization: Bearer <admin-key>}——守卫对公开面放行 Bearer。
 * <p>
 * <b>链序契约（两个拦截器必须同类且 {@link #sessionGuard()} 先声明）</b>：拦截器链
 * 顺序 = {@code router.addInterceptors} 注册顺序，同类内按方法声明顺序生成。若转发
 * 拦截器先执行，未登录请求只要带上查询串 {@code gatewayId} 就会被整请求转发（转发
 * 时由本服务注入远端 admin key），远端必然鉴权通过——管理面被绕开。守卫在前即可
 * 杜绝：先验会话/Bearer，再允许转发。
 * <p>
 * 守卫不拦截：{@code /login}、{@code /logout}（模式不覆盖）、{@code /healthz}、
 * {@code /readyz}、数据面（model-apis 的 base-path）与静态资源（登录页可加载）。
 * {@code GET /openapi.json} 由守卫直出（见 {@link #guardAssets}）。
 * <p>
 * 会话存进程内存：重启后失效需重新登录（多实例不共享；需要时 feat 提供 Redis
 * session）。登录无速率限制（限流能力已整体移除，与管理面现状一致）。
 */
@Controller
public class AccessController {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    /** 会话里的登录标记（会话存在即视为已登录，标记为将来非管理员会话预留判别）。 */
    private static final String SESSION_ADMIN = "admin";
    /**
     * 管理台专属端点前缀（拦截模式集表达不了例外，在守卫里逐一判断）：这些路径
     * 只认会话、不放行 Bearer。公开面其余路径维持双通道。
     */
    private static final String[] SESSION_ONLY_PREFIXES = {
            "/admin/usage", "/admin/config", "/admin/logs", "/admin/gateway-instances",
    };
    /** 在线 OpenAPI 文档（公开面，双通道）。 */
    private static final String OPENAPI_PATH = "/openapi.json";
    /** classpath 文档资源（源文件 src/main/resources/openapi.json，唯一真源）。 */
    private static final String OPENAPI_RESOURCE = "/openapi.json";

    @Autowired
    private ProviderRegistry providerRegistry;
    @Autowired
    private GatewayProber gatewayProber;

    // ------------------------------------------------------------------ 登录端点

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
        if (key == null || key.trim().isEmpty() || !keyMatches(key)) {
            throw new HttpException(HttpStatus.UNAUTHORIZED, "管理密钥错误或管理面未启用");
        }
        // 常量时间比对通过：此刻才创建会话（Set-Cookie 由框架在创建时刻下发）
        ctx.session().put(SESSION_ADMIN, "1");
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

    /**
     * {@code GET /openapi.json}（公开面契约文档，双通道鉴权）——<b>由守卫直接写出，
     * 不 proceed</b>。
     * <p>
     * 框架约束（feat Router 的拦截器包装器只透传 {@code handle}，不透传
     * {@code onHeaderComplete}）：RouterHandler 形态的端点一旦路径被拦截器模式
     * 覆盖，头阶段的写出逻辑不会执行、拿到空响应。这个 GET 资产在守卫内完成
     * 鉴权与输出。
     *
     * @return 是否已命中并完成响应（true = 拦截器到此为止）
     */
    private boolean guardAssets(Context context, HttpRequest request) throws IOException {
        if ("GET".equalsIgnoreCase(request.getMethod()) && OPENAPI_PATH.equals(request.getRequestURI())) {
            if (authorized(request) || context.session().get(SESSION_ADMIN) != null) {
                writeBody(context, HttpStatus.OK, "OK", "application/json", openApiBytes());
            } else {
                unauthorized(context);
            }
            return true;
        }
        return false;
    }

    /**
     * 守卫内写响应（与转发拦截器同款：set 状态/头 + write，future 由 Router 在
     * 拦截器返回后完成——不手动 complete）。
     */
    private static void writeBody(Context context, HttpStatus status, String reason,
                                  String contentType, byte[] bytes) throws IOException {
        context.Response.setHttpStatus(status.value(), reason);
        context.Response.setHeader("Content-Type", contentType);
        context.Response.setContentLength(bytes.length);
        context.Response.write(bytes);
    }

    /**
     * 装载并缓存 openapi.json（首请求时装载；资源缺失返回占位提示——发布形态不带
     * 文档时如实告知而非 500）。
     */
    private static byte[] openApiBytes() {
        byte[] cached = OPENAPI_CACHE;
        if (cached != null) {
            return cached;
        }
        try {
            java.io.InputStream in = AccessController.class.getResourceAsStream(OPENAPI_RESOURCE);
            if (in == null) {
                byte[] missing = "{\"message\":\"openapi.json 未打包\"}".getBytes(UTF8);
                OPENAPI_CACHE = missing;
                return missing;
            }
            try {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
                cached = out.toByteArray();
            } finally {
                in.close();
            }
            OPENAPI_CACHE = cached;
            return cached;
        } catch (IOException e) {
            byte[] failed = "{\"message\":\"openapi.json 读取失败\"}".getBytes(UTF8);
            OPENAPI_CACHE = failed;
            return failed;
        }
    }

    private static volatile byte[] OPENAPI_CACHE;

    // ------------------------------------------------------------------ 路由级拦截器（声明顺序即链序）

    /**
     * 管理台会话守卫：{@code /admin/*}、{@code /api/v1/*} 与 {@code /openapi.json}。
     * 放行顺序：公开静态页 → 管理台专属端点（仅会话）→ 公开面（Bearer 或会话）；
     * 其余 401。
     * <p>
     * 必须声明在 {@link #gatewayRelay()} 之前（链序契约见类注释）。
     */
    @InterceptorMapping({"/admin", "/admin/*", "/api/v1", "/api/v1/*", "/openapi.json"})
    public Interceptor sessionGuard() {
        return (context, future, chain) -> {
            HttpRequest request = context.Request;
            // 守卫直出的 GET 资产（openapi.json，双通道）——命中即完成响应
            if (guardAssets(context, request)) {
                return;
            }
            if (sessionOnly(request.getRequestURI())) {
                if (context.session().get(SESSION_ADMIN) != null) {
                    chain.proceed(context, future);
                } else {
                    unauthorized(context);
                }
                return;
            }
            if (authorized(request) || context.session().get(SESSION_ADMIN) != null) {
                chain.proceed(context, future);
                return;
            }
            unauthorized(context);
        };
    }

    /** 管理台专属端点判定：前缀命中（含子路径，尾斜杠/精确两种形态）。 */
    private static boolean sessionOnly(String uri) {
        for (String prefix : SESSION_ONLY_PREFIXES) {
            if (uri.equals(prefix) || uri.startsWith(prefix + "/")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 网关作用域转发的路由级拦截器（自 {@code GatewayRelayController} 迁入，逻辑不变）。
     * <p>
     * 本网关与被纳管网关共用同一套 {@code /api/v1} 资源接口：请求查询串带 {@code gatewayId}
     * 时，把<b>整个请求</b>（方法 + 路径 + 其余查询参数 + JSON body）原样转发到该网关的同名
     * API，远端 200 响应写回客户端；不带 gatewayId 时 {@code chain.proceed()} 进本地
     * Controller——资源方法对转发零感知（无网关相关签名参数与分支）。
     * <p>
     * 路径白名单即 {@code @InterceptorMapping} 的模式集（与前端 RELAYABLE_PREFIXES 同口径，
     * 五类资源及其子路径）。本地路径不读 body（流一次性）；转发路径独占消费 body，之后不
     * proceed，本地 handler 不会执行。转发是同步阻塞调用（最长 30s，与管理面既有转发同
     * 口径）。转发异常抛 {@code HttpException}，由框架统一渲染错误页（404 实例不存在 /
     * 502 不可达 / 远端业务错误按原状态码透传——见 {@link GatewayProber#relayJson}）。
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
     * admin key 校验（守卫入口，读请求头）：Bearer 管理密钥有效 → true。
     * 服务间调用（GatewayProber 探活 / 远程 reload / 转发）走这条通道。
     * 管理面未启用直接 false（fail-closed）。
     */
    private boolean authorized(HttpRequest request) {
        AdminConfig admin = providerRegistry.config().admin();
        if (!admin.enabled()) {
            return false;
        }
        String token = bearer(request.getHeader("Authorization"));
        if (token.isEmpty()) {
            return false;
        }
        return keyMatches(admin, token);
    }

    /**
     * 密钥比对：常量时间比较（与管理面密钥数同量级的比较，无计时泄露）。
     * 登录（body 里的密钥）与守卫（Bearer）共用同一把钥匙。
     */
    private boolean keyMatches(String key) {
        return keyMatches(providerRegistry.config().admin(), key);
    }

    private static boolean keyMatches(AdminConfig admin, String token) {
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

    /**
     * 401 短路：JSON 错误体（前端 request() 解析 message 后统一退出到登录界面）。
     * 不 proceed——Router 在拦截器返回后完成请求 Future。
     */
    private static void unauthorized(Context context) throws IOException {
        byte[] bytes = "{\"message\":\"未登录或会话已过期\"}".getBytes(UTF8);
        context.Response.setHttpStatus(HttpStatus.UNAUTHORIZED);
        context.Response.setHeader("Content-Type", "application/json");
        context.Response.setContentLength(bytes.length);
        context.Response.write(bytes);
    }

    // ------------------------------------------------------------------ 转发辅助（迁入）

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

    /** 查询串单值（多值取第一个）。 */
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

    /** Java 8 口径的 URL 编码：form 编码的 + 换回 %20。 */
    private static String urlEncode(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setProviderRegistry(ProviderRegistry providerRegistry) {
        this.providerRegistry = providerRegistry;
    }

    public void setGatewayProber(GatewayProber gatewayProber) {
        this.gatewayProber = gatewayProber;
    }
}

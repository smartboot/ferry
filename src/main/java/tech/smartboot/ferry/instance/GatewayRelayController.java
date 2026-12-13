/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.instance;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.InterceptorMapping;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.Interceptor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.Map;

/**
 * 网关作用域转发的路由级拦截器（{@code @InterceptorMapping} 声明式注册）。
 * <p>
 * 本网关与被纳管网关共用同一套 {@code /api/v1} 资源接口：请求查询串带 {@code gatewayId}
 * 时，把<b>整个请求</b>（方法 + 路径 + 其余查询参数 + JSON body）原样转发到该网关的同名
 * API，远端 200 响应写回客户端；不带 gatewayId 时 {@code chain.proceed()} 进本地
 * Controller——资源方法对转发零感知（无网关相关签名参数与分支）。
 * <p>
 * 与方法级 {@code MethodInterceptor} 方案的差别：这里拿得到完整 {@link Context}（原始
 * 请求），路径/查询/body 不需要从方法签名重建——方法签名因此回归纯业务形态，转发
 * 协议只剩一条：查询串 {@code gatewayId}（对 GET/POST/PUT/DELETE 一视同仁）。
 * <p>
 * 路径白名单即 {@code @InterceptorMapping} 的模式集（与前端 RELAYABLE_PREFIXES 同口径，
 * 五类资源及其子路径）：白名单外的 /admin、/gateway-instances 等管理面端点不经过本拦截器。
 * <p>
 * 本地路径不读 body（流一次性）；转发路径独占消费 body，之后不 proceed，本地 handler
 * 不会执行。转发是同步阻塞调用（最长 30s，与管理面既有转发同口径）。转发异常抛
 * {@code HttpException}，由框架统一渲染错误页（404 实例不存在 / 502 不可达 / 远端
 * 业务错误按原状态码透传——见 {@link GatewayProber#relayJson}）。
 * <p>
 * 拦截器以 {@code @Controller} 方法承载（{@code @InterceptorMapping} 不允许标在 @Bean 上），
 * 实例经 Controller 的 setter 注入获得 {@link GatewayProber}；本类不声明任何
 * {@code @RequestMapping}，只注册拦截器不注册路由。
 */
@Controller
public class GatewayRelayController {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    @Autowired
    private GatewayProber gatewayProber;

    /**
     * 网关作用域转发：查询串带 {@code gatewayId} → 转发到被纳管网关；否则放行本地。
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
                throw new tech.smartboot.feat.core.common.exception.HttpException(
                        tech.smartboot.feat.core.common.HttpStatus.BAD_REQUEST,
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

    public void setGatewayProber(GatewayProber gatewayProber) {
        this.gatewayProber = gatewayProber;
    }
}

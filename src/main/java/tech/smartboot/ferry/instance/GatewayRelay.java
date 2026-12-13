/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.instance;

import tech.smartboot.feat.cloud.annotation.interceptor.InterceptorBinding;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 网关作用域转发标注：本网关与被纳管网关共用同一套资源接口，请求带 {@code gatewayId}
 * 时由 {@link GatewayRelayInterceptor} 把调用转发到该网关的同名 API，方法体只保留本地逻辑。
 * <p>
 * 标注在 {@code /api/v1} 资源 Controller 的方法上（AOT 把绑定拦截器加入该方法调用链，
 * 链序在类级鉴权之后）。gatewayId 的取位与 Feat 参数绑定一一对应：
 * <ul>
 *   <li>无 JSON body 的方法（GET/DELETE/无体 POST）：签名保留
 *       {@code @Param("gatewayId") Long gatewayId}，拦截器按<b>参数名</b>定位其值；</li>
 *   <li>带 JSON body 的方法（POST/PUT）：拦截器从 body 读 {@code "gatewayId"} 字段
 *       （转发前剥离，防远端递归）。</li>
 * </ul>
 * 两个位置都取不到 gatewayId（本地调用）时拦截器直接放行进方法体。
 * <p>
 * <b>参数名约定</b>（编译需 {@code -parameters}，形参名为运行期转发协议的一部分）：
 * <ul>
 *   <li>{@code path} 中 {@code {name}} 占位符按同名形参的值替换（路径参数）；</li>
 *   <li>名为 {@code gatewayId} 的形参是转发标记，不参与路径/查询；</li>
 *   <li>其余形参（非 JSONObject body、非占位）按「形参名 = 查询参数名」重建查询串，
 *       null 值跳过——与各方法 {@code @Param} 声明同名，即过滤参数原样透传。</li>
 * </ul>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
@InterceptorBinding(GatewayRelayInterceptor.class)
public @interface GatewayRelay {

    /**
     * 远端资源路径（含查询串前的路径部分）。{@code {name}} 占位符按同名形参值替换，
     * 如 {@code /api/v1/providers/{id}/enable}。
     */
    String path();

    /**
     * HTTP 方法名（GET/POST/PUT/DELETE，与方法的 @RequestMapping 一致，转发原样使用）。
     * 用 String 而不是 RequestMethod 枚举：枚举在 feat-cloud-aot（provided）里，
     * 运行期注解解析会 ClassNotFoundException。
     */
    String method();
}

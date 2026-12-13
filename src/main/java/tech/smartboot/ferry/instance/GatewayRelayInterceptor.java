/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.instance;

import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.interceptor.InvocationContext;
import tech.smartboot.feat.cloud.interceptor.MethodInterceptor;

import java.lang.reflect.Parameter;

/**
 * 网关作用域转发拦截器（{@link GatewayRelay} 的绑定实现）。
 * <p>
 * 标注了 {@code @GatewayRelay} 的资源方法，请求带 gatewayId 时在这里短路转发到被纳管
 * 网关的同名 API（远端 200 响应解析为 JSON 直接返回），不带则 {@code proceed()} 走本地
 * 方法体——业务方法对转发零感知。转发细节（实例查找 404、远端错误按原状态码、不可达
 * 502、body 剥离 gatewayId 防递归）都在 {@link GatewayProber#relayJson}。
 * <p>
 * 短路返回值是 JSONObject，与资源 Controller 的方法返回类型兼容（生成代码按目标返回
 * 类型收口）。实例是全局单例（Feat 拦截器语义），无请求级状态；转发是同步阻塞调用
 * （最长 30s，与原方法内转发同口径——管理面低频操作）。
 */
@Bean("gatewayRelayInterceptor")
public class GatewayRelayInterceptor implements MethodInterceptor {

    @Autowired
    private GatewayProber gatewayProber;

    @Override
    public Object intercept(InvocationContext context) throws Exception {
        GatewayRelay relay = context.getMethod().getAnnotation(GatewayRelay.class);
        if (relay == null) {
            // 防御：链上出现未标注方法（绑定只应命中标注方法），原样放行
            return context.proceed();
        }
        Object[] args = context.getParameters();
        Parameter[] params = context.getMethod().getParameters();

        // gatewayId 定位 + body 识别（一遍扫描）
        Long gatewayId = null;
        JSONObject body = null;
        for (int i = 0; i < params.length; i++) {
            if (args[i] instanceof JSONObject) {
                body = (JSONObject) args[i];
            } else if ("gatewayId".equals(params[i].getName()) && args[i] instanceof Long) {
                gatewayId = (Long) args[i];
            }
        }
        if (gatewayId == null && body != null) {
            gatewayId = body.getLong("gatewayId");
        }
        if (gatewayId == null) {
            return context.proceed();
        }

        // 路径占位替换 + 查询串重建：非占位、非 gatewayId、非 body 的形参按名透传
        String template = relay.path();
        StringBuilder path = new StringBuilder(template);
        java.util.List<String> pairs = new java.util.ArrayList<String>();
        for (int i = 0; i < params.length; i++) {
            String name = params[i].getName();
            String token = "{" + name + "}";
            if (template.contains(token)) {
                path = new StringBuilder(path.toString().replace(token, String.valueOf(args[i])));
            } else if (args[i] instanceof JSONObject || "gatewayId".equals(name)) {
                continue;
            } else if (args[i] != null) {
                pairs.add(name);
                pairs.add(String.valueOf(args[i]));
            }
        }
        String target = pairs.isEmpty()
                ? path.toString()
                : GatewayProber.relayQuery(path.toString(), pairs.toArray(new String[0]));
        return gatewayProber.relayJson(gatewayId, relay.method(), target, body);
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setGatewayProber(GatewayProber gatewayProber) {
        this.gatewayProber = gatewayProber;
    }
}

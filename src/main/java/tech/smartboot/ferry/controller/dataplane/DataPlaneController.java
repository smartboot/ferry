/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.dataplane;

import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.Router;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;


/**
 * 数据面与健康的 HTTP 入口（@Controller）。
 * <p>
 * 健康端点是纯值返回方法：healthz 直接返回 JSON；readyz 未就绪抛
 * {@link HttpException}(503)——探活器（K8s / 负载均衡）只看状态码。
 * <p>
 * 数据面必须保持 {@link RouterHandler} 形态（{@code @RequestMapping("/*")} 返回值在
 * 启动期注册为通配路由）：model-apis 的路由是配置驱动的，编译期不可知；转发链路需要
 * 头阶段鉴权、请求体异步读取装配（AsyncBodyReadUpgrade）、连接断开取消（onClose）和
 * future 完成语义——普通方法只有"收完 body 再调用"一种模型，覆盖不了。
 * 每个请求从 {@code RouterTable}（@Bean）取 volatile 路由表，热更新整体替换。
 * <p>
 * Controller 实例不进 Bean 容器（无法被 @Autowired 注入），本类与
 * {@code AdminController} 之间没有相互引用，共同依赖 {@code RouterTable} 等 @Bean。
 */
@Controller
public class DataPlaneController {

    @Autowired
    private RouterTable routerTable;
    @Autowired
    private ProviderRegistry providerRegistry;

    /**
     * 进程存活检查：不依赖上游。
     */
    @RequestMapping(value = "/healthz", method = RequestMethod.GET)
    public JSONObject healthz() {
        JSONObject json = new JSONObject();
        json.put("status", "ok");
        return json;
    }

    /**
     * 就绪检查：配置中的 Provider 连接客户端已初始化；不主动探测供应商 API。
     */
    @RequestMapping(value = "/readyz", method = RequestMethod.GET)
    public JSONObject readyz() {
        if (!providerRegistry.isReady()) {
            throw new HttpException(HttpStatus.SERVICE_UNAVAILABLE, "not ready");
        }
        JSONObject json = new JSONObject();
        json.put("status", "ok");
        return json;
    }

    /**
     * 数据面通配入口：注册阶段只执行一次，所有连接共享。每个请求都从 RouterTable 取
     * 当前路由表——热更新替换后，新请求立即走新表。
     * <p>
     * HTTP/1.1 的路由分发与响应写出在<b>头阶段</b>（{@link #onHeaderComplete}）完成；
     * body 阶段的 handle 到达时响应通常已写出（或已挂异步升级）。走到这里且响应未写，
     * 说明请求经过了路由级拦截器包装（守卫的 {@code /api/v1/*} 模式覆盖使未注册路径
     * 不再进头阶段分发）——补一次头阶段分发，让 RouterTable 的兜底 404/静态资源逻辑
     * 执行。<b>不能调用 {@code router().handle(Request, future)}（Router 的双参 handle
     * 仅支持 HTTP/2，HTTP/1.1 直接抛 UnsupportedOperationException）</b>。
     */
    @RequestMapping("/*")
    public RouterHandler dataPlane() {
        return new RouterHandler() {

            @Override
            public void onHeaderComplete(HttpEndpoint request) throws IOException {
                router().onHeaderComplete(request);
            }

            @Override
            public void handle(Context ctx) throws Throwable {
                dispatchBodyPhase(ctx);
            }

            @Override
            public void handle(Context ctx, CompletableFuture<Void> future) throws Throwable {
                dispatchBodyPhase(ctx);
                future.complete(null);
            }

            /**
             * body 阶段兜底：响应未写过（经拦截器包装、头阶段被跳过——输出流尚未
             * commit；注意 httpStatus 默认就是 OK，不能用状态码判断）时补一次路由分发。
             */
            private void dispatchBodyPhase(Context ctx) throws IOException {
                if (!ctx.Response.getOutputStream().isCommitted()) {
                    router().onHeaderComplete((HttpEndpoint) ctx.Request);
                }
            }

            /**
             * 连接断开 = 调用方不要这个回答了，立刻取消上游。
             * 连接级的，不走路由表。
             */
            @Override
            public void onClose(HttpEndpoint request) {
                router().onClose(request);
            }
        };
    }

    private Router router() {
        return routerTable.router();
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setRouterTable(RouterTable routerTable) {
        this.routerTable = routerTable;
    }

    public void setProviderRegistry(ProviderRegistry providerRegistry) {
        this.providerRegistry = providerRegistry;
    }
}

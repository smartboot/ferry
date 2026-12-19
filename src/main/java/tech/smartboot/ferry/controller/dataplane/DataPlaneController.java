/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.dataplane;

import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.feat.core.server.handler.HttpStaticResourceHandler;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.Router;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.persistence.mapper.ApiKeyGrantMapper;
import tech.smartboot.ferry.persistence.mapper.ApiKeyMapper;
import tech.smartboot.ferry.protocol.Protocol;
import tech.smartboot.ferry.protocol.Responder;
import tech.smartboot.ferry.provider.ProviderRegistry;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;


/**
 * 数据面与健康的 HTTP 入口（@Controller），同时持有并换代数据面路由表
 * （原 RouterTable 的职责，合并至此）。
 * <p>
 * 健康端点是纯值返回方法：healthz 直接返回 JSON；readyz 未就绪抛
 * {@link HttpException}(503)——探活器（K8s / 负载均衡）只看状态码。
 * <p>
 * 数据面必须保持 {@link RouterHandler} 形态（{@code @RequestMapping("/*")} 返回值在
 * 启动期注册为通配路由）：model-apis 的路由是配置驱动的，编译期不可知；转发链路需要
 * 头阶段鉴权、请求体异步读取装配（AsyncBodyReadUpgrade）、连接断开取消（onClose）和
 * future 完成语义——普通方法只有"收完 body 再调用"一种模型，覆盖不了。
 * <p>
 * <b>路由表的持有与换代</b>：{@code router} 是 volatile——换代时重新 build 一个
 * {@link Router} 整体替换，在途请求持旧引用收尾。配置的装载与换代归
 * {@link ConfigCenter}（Bean，启动装载 + 30s 轮询 + CRUD 写后即时触发）；
 * 本类 {@code @Autowired} 它读当前快照，每次分发前对账 {@link ConfigCenter#generation()}
 * 配置换代计数——变了才重建路由表。Controller 不进 Bean 容器（Bean 无法反向调用
 * 本类），代数比对是 Bean 侧配置换代对 Controller 的全部通知通道。换代时序天然
 * 满足"先换连接池（ConfigCenter.reloadFromDb 内），后换路由表（首个请求）"，
 * 配置写后下一个请求即走新表。重建失败（如入口路径冲突漏过了落库校验）保持旧表
 * 继续服务并打日志，同一代不重试——避免每请求重建风暴。
 * <p>
 * 装配时序：Controller 单元默认 order=127（{@code Byte.MAX_VALUE}），容器全部
 * {@code @Autowired} → 全部 postConstruct（order 升序）→ 全部路由注册——本类
 * {@code @PostConstruct} 运行时 config(0)/forwarder(50)/registry(100) 均已就绪，
 * 注册阶段调用 {@code dataPlane()} 工厂方法时路由表必然已初始化。
 */
@Controller
public class DataPlaneController {

    /** openai 协议的默认路由（挂在 base-path 之后），与 ModelApiHandler 的端点分发一致。 */
    private static final String[] OPENAI_ENDPOINTS = {"/v1/chat/completions", "/v1/completions", "/v1/embeddings", "/v1/models"};
    /** anthropic 协议的默认路由。 */
    private static final String[] ANTHROPIC_ENDPOINTS = {"/v1/messages", "/v1/models"};

    /** 配置中心：当前快照与配置代数的唯一来源（装载、30s 轮询、CRUD 即时触发都在它） */
    @Autowired
    private ConfigCenter configCenter;
    /** 就绪检查用（连接池是否就绪） */
    @Autowired
    private ProviderRegistry providerRegistry;
    @Autowired
    private Forwarder forwarder;
    /** 消费者鉴权（逐请求查库）：字段名必须等于 Mapper Bean 名（接口简单名首字母小写） */
    @Autowired
    private ApiKeyMapper apiKeyMapper;
    /** 授权关系权限校验：同上，字段名即 Bean 名 */
    @Autowired
    private ApiKeyGrantMapper apiKeyGrantMapper;

    /** 当前生效路由表（volatile：换代整体替换，在途请求持旧引用收尾）。 */
    private volatile Router router;
    /** 本表构建自的配置代数。 */
    private volatile long builtGeneration;
    /** 重建失败的那一代（同代不重试；下一代配置变化恢复尝试）。 */
    private volatile long failedGeneration = -1;
    /** 重建互斥（双检：拿到锁后再核一次代数，并发请求只触发一次重建）。 */
    private final Object rebuildLock = new Object();

    /**
     * 启动装配：按 ConfigCenter 装载的初始快照构建第一代表。
     * 构建失败（配置非法）抛异常 → 容器启动失败，进程不带着坏配置对外服务。
     */
    @PostConstruct
    public void init() {
        rebuild(configCenter.current(), configCenter.generation());
    }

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
     * 数据面通配入口：注册阶段只执行一次，所有连接共享。每个请求先对账配置代数
     * （变了就地换代），再走当前路由表——热更新替换后，新请求立即走新表。
     * <p>
     * HTTP/1.1 的路由分发与响应写出在<b>头阶段</b>（{@link #onHeaderComplete}）完成；
     * body 阶段的 handle 到达时响应通常已写出（或已挂异步升级）。走到这里且响应未写，
     * 说明请求经过了路由级拦截器包装（守卫的 {@code /api/v1/*} 模式覆盖使未注册路径
     * 不再进头阶段分发）——补一次头阶段分发，让兜底 404/静态资源逻辑执行。
     * <b>不能调用 {@code router().handle(Request, future)}（Router 的双参 handle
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

    // ------------------------------------------------------------------ 路由表持有与换代

    /**
     * 当前路由表（每次分发前对账配置代数，落后则就地重建）。
     */
    private Router router() {
        long current = configCenter.generation();
        if (current != builtGeneration && current != failedGeneration) {
            synchronized (rebuildLock) {
                current = configCenter.generation();
                if (current != builtGeneration && current != failedGeneration) {
                    try {
                        rebuild(configCenter.current(), current);
                    } catch (Throwable error) {
                        // 重建失败保持旧表继续服务；同代不重试（避免每请求重建风暴），
                        // 下一次配置变更（新代数）恢复尝试。错误 loudly 落日志。
                        failedGeneration = current;
                        tech.smartboot.feat.core.common.logging.Logger logger =
                                tech.smartboot.feat.core.common.logging.LoggerFactory.getLogger(DataPlaneController.class);
                        logger.warn("路由表重建失败（保持旧表）: " + error);
                    }
                }
            }
        }
        return router;
    }

    /**
     * 用给定配置快照构建新路由表并原子替换。锁内单线程调用（init 或 router() 的重建）。
     */
    private void rebuild(FerryConfig config, long generation) {
        Router table = build(config);
        this.router = table;
        this.builtGeneration = generation;
    }

    /**
     * 数据面路由表：model-apis 的 base-path + 协议端点 -> ModelApiHandler，尾挂
     * {@code /*} 兜底 404。
     */
    private Router build(FerryConfig config) {
        Router table = new Router();
        for (ModelApiConfig api : config.modelApis()) {
            ModelApiHandler handler = new ModelApiHandler(forwarder, api, apiKeyMapper, apiKeyGrantMapper);
            String prefix = api.basePath();
            String[] endpoints = Protocol.isAnthropic(api.protocol())
                    ? ANTHROPIC_ENDPOINTS : OPENAI_ENDPOINTS;
            for (String endpoint : endpoints) {
                table.route(prefix + endpoint, handler);
            }
        }
        table.route("/*", notFoundHandler());
        return table;
    }

    /**
     * 兜底 404——但在回 404 之前先看 {@code classpath:static} 里有没有对应资源：
     * 前端管理台的构建产物打进 JAR 后由这里服务（单 JAR 交付形态）。
     * <p>
     * 数据面路由（base-path + 协议端点）永远优先于静态资源——管理台资源名
     * 与 {@code /v1/*} 形态天然不重叠，但入口配置是用户数据，不能反过来让静态资源
     * 抢占数据面路径。用 Feat Core 的 {@link HttpStaticResourceHandler}（classpath 分支）：
     * 内容类型、gzip 协商、路径穿越防护都是它的职责，这里只做存在性探测与委托。
     * 资源不存在（含打包时未带前端的发布形态）则保持原 404 行为不变。
     */
    private static RouterHandler notFoundHandler() {
        return new RouterHandler() {
            private final HttpStaticResourceHandler staticHandler = new HttpStaticResourceHandler(
                    opt -> opt.baseDir("classpath:static"));

            @Override
            public void onHeaderComplete(HttpEndpoint request) throws IOException {
                if (serveStatic(request)) {
                    return;
                }
                Responder.error(request, 404, "unknown path: " + request.getRequestURI(),
                        "invalid_request_error", "not_found");
            }

            @Override
            public void handle(Context ctx) {
            }

            @Override
            public void handle(Context ctx, CompletableFuture<Void> future) {
                future.complete(null);
            }

            @Override
            public void onClose(HttpEndpoint request) {
            }

            /**
             * 命中静态资源时开始响应并返回 true。只接受 GET/HEAD（静态语义）。
             * 探测与 {@code HttpStaticResourceHandler#handleClassPath} 同一口径：
             * 它的 classPath 是 "static"（无斜杠），拼接收<b>带前导斜杠的 URI</b>；
             * "/" 回落 index.html、无扩展名回落 .html。
             */
            private boolean serveStatic(HttpEndpoint request) {
                String method = request.getMethod();
                if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                    return false;
                }
                String uri = request.getRequestURI();
                if (uri.indexOf("..") >= 0) {
                    // 穿越形态直接按数据面 404 处理（handleClassPath 也会拦，这里省一次委托）
                    return false;
                }
                if (uri.isEmpty() || "/".equals(uri)) {
                    // 根路径映射到入口页；不能把 "/" 原样交给 handleClassPath——
                    // jar 里 "static/" 目录本身是个可命中资源，会以 0 字节 octet-stream 落盘
                    uri = "/index.html";
                }
                ClassLoader loader = HttpStaticResourceHandler.class.getClassLoader();
                if (loader.getResource("static" + uri) == null) {
                    String fallback = uri.lastIndexOf('.') <= uri.lastIndexOf('/')
                            ? "static" + uri + ".html" : null;
                    if (fallback == null || loader.getResource(fallback) == null) {
                        return false;
                    }
                }
                // index.html 必须每次回源校验（hash 化的 assets 可以永久缓存）
                if (uri.endsWith("index.html")) {
                    request.getResponse().setHeader("Cache-Control", "no-cache, must-revalidate");
                }
                try {
                    staticHandler.handleClassPath(request, new CompletableFuture<Void>(), uri);
                    return true;
                } catch (Throwable error) {
                    // 静态服务失败回退 404：管理台是旁路，不拖垮数据面错误语义
                    return false;
                }
            }
        };
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setConfigCenter(ConfigCenter configCenter) {
        this.configCenter = configCenter;
    }

    public void setProviderRegistry(ProviderRegistry providerRegistry) {
        this.providerRegistry = providerRegistry;
    }

    public void setForwarder(Forwarder forwarder) {
        this.forwarder = forwarder;
    }

    public void setApiKeyMapper(ApiKeyMapper apiKeyMapper) {
        this.apiKeyMapper = apiKeyMapper;
    }

    public void setApiKeyGrantMapper(ApiKeyGrantMapper apiKeyGrantMapper) {
        this.apiKeyGrantMapper = apiKeyGrantMapper;
    }
}

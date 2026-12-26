/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.dataplane;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.Feat;
import tech.smartboot.feat.cloud.AsyncBodyReadUpgrade;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.cloud.annotation.PreDestroy;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.core.client.HttpPost;
import tech.smartboot.feat.core.common.FeatUtils;
import tech.smartboot.feat.core.common.HeaderName;
import tech.smartboot.feat.core.common.HeaderValue;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.Router;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.config.RouteStrategy;
import tech.smartboot.ferry.config.UpstreamConfig;
import tech.smartboot.ferry.protocol.Protocol;
import tech.smartboot.ferry.protocol.Responder;
import tech.smartboot.ferry.protocol.Wire;
import tech.smartboot.ferry.service.UpstreamService;

import java.io.IOException;
import java.nio.channels.AsynchronousChannelGroup;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 数据面：通配入口、路由表构建、消费者鉴权、端点预检、请求体读取、模型选路与上游转发。
 * <p>
 * 一次转发（{@link #attempt}）：按候选 {@link RouteStrategy} 改写请求体 model、拼接上游地址、
 * 携带鉴权头经 Feat 发起请求；上游非 200 且还有候选时切换下一个，否则把状态码、响应头、
 * 响应体回写客户端；候选耗尽返回 502。provider 配置按名称经 {@link UpstreamService} 解析
 * （{@code config(provider)} / {@code isReady()}）。
 * <p>
 * 路由表是配置的派生物，生成与持有都在 {@link ConfigCenter}：挂点 {@code ApiRoute} 委托本类
 * 过程方法（Bean 无法反向引用 Controller），工厂由本类在 {@code @PostConstruct}
 * （order=127，晚于 ConfigCenter=1）登记并触发初始构建（失败上抛 = fail-fast 启动）；
 * 此后换代在 ConfigCenter.reloadFromDb 内重建（失败保旧表），本类每次分发直读
 * {@link ConfigCenter#router()}（volatile 原子替换——换代后新请求立即走新表，在途请求持旧表收尾）。
 * <p>
 * 路由表内容：model-apis 的 base-path + 协议端点（{@link Protocol#clientEndpoints}）
 * → {@code ApiRoute}（内部类，持该入口配置、一行委托本类过程方法）。未注册路径
 * 由 feat {@link Router} 默认处理器回裸 404（纯 API 网关：管理台只在开发期经
 * vite dev server 访问，不随 JAR 交付）。
 * <p>
 * 数据面必须保持 {@link RouterHandler} 形态（{@code @RequestMapping("/*")} 返回值在
 * 启动期注册为通配路由）：model-apis 的路由是配置驱动的，编译期不可知；转发链路需要
 * 头阶段鉴权、请求体异步读取装配（AsyncBodyReadUpgrade）、连接断开回调（onClose）和
 * future 完成语义——普通方法只有"收完 body 再调用"一种模型，覆盖不了。
 */
@Controller
public class DataPlaneController {

    /**
     * 请求体上限：头阶段按 Content-Length 校验，超限直接拒（413）。
     */
    private static final int MAX_BODY_SIZE = 8 * 1024 * 1024;
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger();

    /**
     * 配置中心：当前快照与配置代数的唯一来源（装载、30s 轮询、CRUD 即时触发都在它）
     */
    @Autowired
    private ConfigCenter configCenter;
    /**
     * 上游服务：按 provider 名解析当前生效的连接/配置（就绪检查与候选连接获取都走它）。
     */
    @Autowired
    private UpstreamService upstreamService;
    /**
     * 消费者鉴权裁决（apiKeyAuthorizer Bean，入口层只拿一个协作者）
     */
    @Autowired
    private ApiKeyAuthorizer apiKeyAuthorizer;

    /**
     * 上游转发的公共 IO 线程组：每次转发经 {@code Feat.postJson(url, options -> options.group(...), ...)}
     * 挂到同一组，避免每条新建连接各开一组线程（AIO 连接销毁才释放）。
     */
    private AsynchronousChannelGroup channelGroup;
    private ExecutorService channelGroupExecutor;

    /**
     * 本表构建自的配置装载时刻（anthropic /v1/models 的 created_at；buildRouter 成功时刷新）。
     */
    private volatile long routesLoadedAtMillis;

    /**
     * 启动装配：登记路由表工厂并触发初始构建（构建在 ConfigCenter，失败上抛
     * → 容器启动失败，进程不带着坏配置对外服务）。工厂方向只能是
     * Controller → Bean：ApiRoute 挂点委托本类过程方法，Bean 无法反向引用 Controller。
     */
    @PostConstruct
    public void init() {
        channelGroupExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread thread = new Thread(r, "ferry-dataplane-io-" + THREAD_SEQ.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        try {
            channelGroup = AsynchronousChannelGroup.withThreadPool(channelGroupExecutor);
        } catch (IOException e) {
            channelGroupExecutor.shutdownNow();
            throw new IllegalStateException("创建数据面 IO 线程组失败", e);
        }
        configCenter.setRouterFactory(this::buildRouter);
        configCenter.rebuildRouter();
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
     * 就绪检查：配置快照已装载；不主动探测供应商 API。
     */
    @RequestMapping(value = "/readyz", method = RequestMethod.GET)
    public JSONObject readyz() {
        if (!upstreamService.isReady()) {
            throw new HttpException(HttpStatus.SERVICE_UNAVAILABLE, "not ready");
        }
        JSONObject json = new JSONObject();
        json.put("status", "ok");
        return json;
    }

    /**
     * 数据面通配入口：注册阶段只执行一次，所有连接共享。每次分发走当前路由表
     * （ConfigCenter 换代时原子替换——热更新后，新请求立即走新表）。
     * <p>
     * HTTP/1.1 的路由分发与响应写出在<b>头阶段</b>完成；
     * body 阶段的 handle 到达时响应通常已写出（或已挂异步升级）。走到这里且响应未写，
     * 说明请求经过了路由级拦截器包装（守卫的 {@code /api/v1/*} 模式覆盖使未注册路径
     * 不再进头阶段分发）——补一次头阶段分发，让兜底 404 逻辑执行。
     * <b>不能调用 {@code router().handle(Request, future)}（Router 的双参 handle
     * 仅支持 HTTP/2，HTTP/1.1 直接抛 UnsupportedOperationException）</b>。
     */
    @RequestMapping("/*")
    public RouterHandler dataPlane() {
        return new RouterHandler() {

            @Override
            public void onHeaderComplete(HttpEndpoint request) throws IOException {
                configCenter.router().onHeaderComplete(request);
            }

            @Override
            public void handle(Context ctx) {
                throw new UnsupportedOperationException();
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
                    configCenter.router().onHeaderComplete((HttpEndpoint) ctx.Request);
                }
            }

            /**
             * 连接断开回调，转交当前路由表（连接级，不按请求路径匹配）。
             */
            @Override
            public void onClose(HttpEndpoint request) {
                configCenter.router().onClose(request);
            }
        };
    }

    // ------------------------------------------------------------------ 路由表（生成在 ConfigCenter）

    /**
     * 路由表工厂（登记给 ConfigCenter，启动初始构建与每次换代都走它）：
     * model-apis 的 base-path + 协议端点（{@link Protocol#clientEndpoints}）
     * → {@link ApiRoute}（持该入口配置，委托本类过程方法）。
     * routesLoadedAtMillis 在构建成功时最后刷新——构建失败时保持旧值，与旧表一致
     * （anthropic /v1/models 的列表稳定性以配置换代为准）。
     */
    private Router buildRouter(FerryConfig config) {
        Router table = new Router();
        for (ModelApiConfig api : config.modelApis()) {
            ApiRoute route = new ApiRoute(api);
            String prefix = api.basePath();
            for (String endpoint : Protocol.clientEndpoints(api.protocol())) {
                table.route(prefix + endpoint, route);
            }
        }
        this.routesLoadedAtMillis = configCenter.loadedAtMillis();
        return table;
    }

    /**
     * 一个模型 API 入口在路由表上的挂点：只持该入口的配置快照，四个回调一行委托
     * 本类的过程方法（过程与状态都在 controller，handler 不承载逻辑）。
     */
    private final class ApiRoute implements RouterHandler {
        final ModelApiConfig api;

        ApiRoute(ModelApiConfig api) {
            this.api = api;
        }

        @Override
        public void onHeaderComplete(HttpEndpoint request) throws IOException {
            if (!apiKeyAuthorizer.authorize(api, request) || !precheck(api, request)) {
                return;
            }
            long contentLength = request.getContentLength();
            if (contentLength > MAX_BODY_SIZE) {
                throw new HttpException(HttpStatus.PAYLOAD_TOO_LARGE);
            }
            if (contentLength > 0 && request.getUpgrade() == null) {
                request.setUpgrade(new AsyncBodyReadUpgrade(request, (int) contentLength));
            }
        }

        @Override
        public void handle(Context ctx) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void handle(Context ctx, CompletableFuture<Void> future) throws Throwable {
            HttpRequest request = ctx.Request;
            Object body = JSON.parse(request.getInputStream());
            if (!(body instanceof JSONObject)) {
                throw new IllegalArgumentException("请求体不是合法的 JSON 对象");
            }
            JSONObject payload = (JSONObject) body;

            // 识别模型
            String model = payload.getString("model");
            if (model == null || model.trim().isEmpty()) {
                Responder.error(request, api.protocol(), 400, "缺少 model 字段", "invalid_request_error", "missing_model");
                future.complete(null);
                return;
            }
            model = model.trim();

            //路由策略
            List<RouteStrategy> candidates = api.planCandidates(model);
            if (FeatUtils.isEmpty(candidates)) {
                Responder.error(request, api.protocol(), 404, "模型未配置: " + model + "（该入口下可用: " + api.exposedModels() + "）", "invalid_request_error", "model_not_found");
                future.complete(null);
                return;
            }

            //planCandidates 返回的是不可变列表，降级时要逐个出队，这里拷贝一份
            candidates = new ArrayList<>(candidates);
            RouteStrategy route = pollUpstream(candidates);
            if (route == null) {
                Responder.gatewayError(request, api.protocol(), 502, "模型 " + model + " 没有可用的上游");
                future.complete(null);
                return;
            }
            attempt(ctx, future, payload, api, route, candidates);
        }

        @Override
        public void onClose(HttpEndpoint request) {
        }
    }

    // ------------------------------------------------------------------ 入口：鉴权、预检、读体

    /**
     * 端点分发按入口协议（{@link Protocol#clientEndpoints}）：模型列表 GET 本地返回
     * （各自协议的形状），其余 POST 走转发。请求体超限在这里按 Content-Length 直接拒
     * （413），不进异步读取——客户端不必白传 8MB 之后才收到错误。
     */
    private boolean precheck(ModelApiConfig api, HttpRequest request) {
        String endpoint = endpointOf(api, request);
        boolean anthropic = Protocol.isAnthropic(api.protocol());
        if (Protocol.CEP_MODELS.equals(endpoint)) {
            if (!"GET".equalsIgnoreCase(request.getMethod())) {
                Responder.error(request, api.protocol(), 405, "method not allowed: " + request.getMethod(), "invalid_request_error", "method_not_allowed");
            } else {
                Responder.json(request, 200, anthropic ? api.anthropicModelsJson(routesLoadedAtMillis) : api.modelsJson());
            }
            return false;
        }
        if (!Protocol.clientEndpoints(api.protocol()).contains(endpoint)) {
            Responder.error(request, api.protocol(), 404, "unknown endpoint: " + endpoint, "invalid_request_error", anthropic ? "not_found_error" : "unknown_endpoint");
            return false;
        }
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            Responder.error(request, api.protocol(), 405, "method not allowed: " + request.getMethod(), "invalid_request_error", "method_not_allowed");
            return false;
        }
        String contentType = request.getHeader(HeaderName.CONTENT_TYPE);
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith(HeaderValue.ContentType.APPLICATION_JSON)) {
            Responder.error(request, api.protocol(), 415, "Content-Type must be application/json", "invalid_request_error", "unsupported_media_type");
            return false;
        }
        if (request.getContentLength() > MAX_BODY_SIZE) {
            Responder.error(request, api.protocol(), 413, "请求体过大: " + request.getContentLength() + " bytes，上限 " + MAX_BODY_SIZE, "invalid_request_error", "request_too_large");
            return false;
        }
        return true;
    }

    private String endpointOf(ModelApiConfig api, HttpRequest request) {
        String endpoint = api.strip(request.getRequestURI());
        return endpoint != null && endpoint.startsWith("/") ? endpoint : request.getRequestURI();
    }

    // ------------------------------------------------------------------ 上游执行


    /**
     * 用候选 route 向上游发起一次请求：非 200 先尝试降级，否则把上游的状态码、响应头、
     * 响应体原样回给客户端。
     */
    private void attempt(Context ctx, CompletableFuture<Void> future, JSONObject payload, ModelApiConfig api, RouteStrategy route, List<RouteStrategy> candidates) {
        UpstreamConfig connection = upstreamService.config(route.provider());
        //请求体里的 model 改写成该候选指定的上游模型名
        payload.put("model", route.upstreamModel());
        String url = connection.baseUrl() + Wire.upstreamEndpoint(api.protocol(), endpointOf(api, ctx.Request), connection.protocol());
        HttpPost post = Feat.postJson(url, options -> options.group(channelGroup), header -> {
            if (Protocol.isAnthropic(connection.protocol())) {
                header.set("x-api-key", connection.apiKey());
                header.set("anthropic-version", Protocol.ANTHROPIC_VERSION);
            } else {
                header.set(HeaderName.AUTHORIZATION, "Bearer " + connection.apiKey());
            }
        }, payload);
        //响应头回调里已切换到下一个候选时置位：关闭旧请求会触发它的 onFailure，据此忽略
        AtomicBoolean switched = new AtomicBoolean();
        post.onResponseHeader(resp -> {
            if (resp.statusCode() != HttpStatus.OK.value()) {
                //尝试降级
                RouteStrategy next = pollUpstream(candidates);
                if (next != null) {
                    switched.set(true);
                    post.close();
                    attempt(ctx, future, payload, api, next, candidates);
                    return;
                }
            }
            // 200或者无可降级的路由策略
            ctx.Response.setHttpStatus(resp.statusCode(), resp.getReasonPhrase());
            resp.getHeaderNames().forEach(headerName -> {
                // 逐跳头（RFC 7230）：连接与分块编码由本网关自己的响应决定，不能透传
                if ("Transfer-Encoding".equalsIgnoreCase(headerName) || "Connection".equalsIgnoreCase(headerName)) {
                    return;
                }
                resp.getHeaders(headerName).forEach(headerValue -> {
                    ctx.Response.addHeader(headerName, headerValue);
                });
            });
        }).onResponseBody((response, bytes, end) -> {
            ctx.Response.write(bytes);
            if (end) {
                ctx.Response.close();
                future.complete(null);
            }
        }).onFailure(throwable -> {
            //已降级（旧请求被关闭）或已收口
            if (switched.get() || future.isDone()) {
                return;
            }
            //响应体已经开始回写，换上游会让客户端收到两份拼接的响应，只能中断
            if (ctx.Response.getOutputStream().isCommitted()) {
                ctx.Response.close();
                future.complete(null);
                return;
            }
            //尝试降级
            RouteStrategy next = pollUpstream(candidates);
            if (next == null) {
                Responder.gatewayError(ctx.Request, api.protocol(), 502, "上游请求失败: " + throwable.getMessage());
                future.complete(null);
                return;
            }
            attempt(ctx, future, payload, api, next, candidates);
        }).submit();
    }

    /**
     * 取出下一个可用候选：跳过 provider 没有配置的条目，候选耗尽返回 null
     */
    private RouteStrategy pollUpstream(List<RouteStrategy> candidates) {
        while (FeatUtils.isNotEmpty(candidates)) {
            RouteStrategy route = candidates.remove(0);
            if (upstreamService.config(route.provider()) != null) {
                return route;
            }
        }
        return null;
    }


    @PreDestroy
    public void destroy() {
        if (channelGroup != null) {
            try {
                channelGroup.shutdownNow();
            } catch (IOException ignored) {
            }
        }
        if (channelGroupExecutor != null) {
            channelGroupExecutor.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setConfigCenter(ConfigCenter configCenter) {
        this.configCenter = configCenter;
    }

    public void setUpstreamService(UpstreamService upstreamService) {
        this.upstreamService = upstreamService;
    }

    public void setApiKeyAuthorizer(ApiKeyAuthorizer apiKeyAuthorizer) {
        this.apiKeyAuthorizer = apiKeyAuthorizer;
    }

}

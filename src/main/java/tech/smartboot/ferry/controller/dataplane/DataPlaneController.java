/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.dataplane;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.AsyncBodyReadUpgrade;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.cloud.annotation.PreDestroy;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.core.client.HttpPost;
import tech.smartboot.feat.core.client.HttpRest;
import tech.smartboot.feat.core.client.HttpResponse;
import tech.smartboot.feat.core.common.HeaderName;
import tech.smartboot.feat.core.common.HeaderValue;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.feat.core.common.io.BodyInputStream;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.feat.core.server.HttpRequest;
import tech.smartboot.feat.core.server.impl.HttpEndpoint;
import tech.smartboot.feat.router.Context;
import tech.smartboot.feat.router.Router;
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.config.FerryConfig;
import tech.smartboot.ferry.config.FallbackConfig;
import tech.smartboot.ferry.config.ModelApiConfig;
import tech.smartboot.ferry.config.ModelConfig;
import tech.smartboot.ferry.config.RouteStrategy;
import tech.smartboot.ferry.metrics.RequestOutcome;
import tech.smartboot.ferry.metrics.UsageMetrics;
import tech.smartboot.ferry.protocol.Protocol;
import tech.smartboot.ferry.protocol.Responder;
import tech.smartboot.ferry.protocol.Wire;
import tech.smartboot.ferry.protocol.adapter.ConversionException;
import tech.smartboot.ferry.protocol.adapter.MessageConverter;
import tech.smartboot.ferry.protocol.adapter.StreamRelay;
import tech.smartboot.ferry.protocol.adapter.UsageJson;
import tech.smartboot.ferry.provider.ProviderConnection;
import tech.smartboot.ferry.provider.ProviderRegistry;
import tech.smartboot.ferry.security.KeyHasher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 数据面全流程的唯一载体（过程式直写）：路由表持有/换代、入口分发、消费者鉴权、
 * 端点预检、请求体读取、模型选路（权重/降级）、上游执行（重试切换/流式与缓冲
 * 中继/跨协议转换接线）、终态记账（指标 + 访问日志）与连接/进程生命周期收口，
 * 全部是本类的私有方法——按请求的生命周期顺序排列，不引入编排类。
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
 * 路由表内容：model-apis 的 base-path + 协议端点（{@link Protocol#clientEndpoints}）
 * → {@code ApiRoute}（内部类，持该入口配置、一行委托本类过程方法）。
 * <p>
 * 一次候选尝试的回调状态收在 {@code CandidateAttempt}（内部类）：头回调决定
 * 切换还是收流，body 回调按流式（StreamRelay 逐段翻译/旁路）或缓冲（收完再整体
 * 转换）两路走。跨协议的形状转换在 {@code protocol.adapter}（MessageConverter /
 * UsageJson / Responder），本类只做编排。计量与访问日志在这里收口：每个请求恰好
 * 一条终态记录（指标 + 一行访问日志），终态信息由 {@link ForwardContext} 承载、
 * 以 {@link RequestOutcome} 快照交给指标。
 * <p>
 * 装配时序：Controller 单元默认 order=127（{@code Byte.MAX_VALUE}），容器全部
 * {@code @Autowired} → 全部 postConstruct（order 升序）→ 全部路由注册——本类
 * {@code @PostConstruct} 运行时 config(0)/configCenter(1)/registry(100) 均已就绪，
 * 注册阶段调用 {@code dataPlane()} 工厂方法时路由表必然已初始化。
 * <p>
 * <b>关停顺序（已知妥协）</b>：destroy 按 order 升序执行，Controller（127）的
 * {@code @PreDestroy} 晚于 ProviderRegistry（100）关闭上游 IO 线程池——进程关停时
 * 在途取消是兜底质量（503 可能写不出，closeRest 可能因线程池已停而无效），记账仍由
 * {@code cancelAllInflight} 完成。热更新排干不受影响（ProviderConnection 的
 * acquire/release/retire 与 Bean 关停独立）。
 */
@Controller
public class DataPlaneController {

    private static final Logger LOGGER = LoggerFactory.getLogger(DataPlaneController.class);

    private static final Charset UTF8 = Charset.forName("UTF-8");
    /** 请求体上限：头阶段按 Content-Length 直接拒，body 阶段（分块流）兜底量。 */
    private static final int MAX_BODY_SIZE = 8 * 1024 * 1024;
    /** 非流式响应体的缓冲上限（跨协议整包转换也在这条限制下）。 */
    private static final int MAX_RELAY_BODY = 16 * 1024 * 1024;
    /** 客户端主动断连的记账状态码（nginx 同款约定：499 = client closed request）。 */
    private static final int CLIENT_CLOSED = 499;
    private static final Set<String> HOP_BY_HOP = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList("connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
                    "proxy-connection", "te", "trailer", "transfer-encoding", "upgrade", "content-length")));
    /**
     * Feat HttpClient 收到 {@code Content-Encoding: gzip} 的上游响应时会自动解压，
     * onResponseBody 给到的已是明文字节。此时 Content-Encoding 头必须一并剥离——
     * 头说 gzip、体是明文，客户端会尝试二次解压而失败。Content-Length 同理（长度已变）。
     */
    private static final String STRIP_AFTER_UPSTREAM_DECOMPRESSION = "content-encoding";

    /** 配置中心：当前快照与配置代数的唯一来源（装载、30s 轮询、CRUD 即时触发都在它） */
    @Autowired
    private ConfigCenter configCenter;
    /** 就绪检查用（连接池是否就绪）；上游执行也从这里取候选连接。 */
    @Autowired
    private ProviderRegistry providerRegistry;
    /** 消费者鉴权裁决（apiKeyAuthorizer Bean，入口层只拿一个协作者） */
    @Autowired
    private ApiKeyAuthorizer apiKeyAuthorizer;
    /** 终态记账（usageMetrics Bean）。可为 null（无容器装配的裸用）——所有调用都要判空。 */
    @Autowired
    private UsageMetrics usageMetrics;

    /** 当前生效路由表（volatile：换代整体替换，在途请求持旧引用收尾）。 */
    private volatile Router router;
    /** 本表构建自的配置代数。 */
    private volatile long builtGeneration;
    /** 重建失败的那一代（同代不重试；下一代配置变化恢复尝试）。 */
    private volatile long failedGeneration = -1;
    /** 重建互斥（双检：拿到锁后再核一次代数，并发请求只触发一次重建）。 */
    private final Object rebuildLock = new Object();
    /** 本表构建自的配置装载时刻（anthropic /v1/models 的 created_at；换代重建时刷新）。 */
    private volatile long routesLoadedAtMillis;
    /** 在途请求注册表：客户端断连与进程关停时按它取消上游交换。 */
    private final Map<HttpRequest, ForwardContext> inflight =
            new ConcurrentHashMap<HttpRequest, ForwardContext>();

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
                        LOGGER.warn("路由表重建失败（保持旧表）: " + error);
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
     * 数据面路由表：model-apis 的 base-path + 协议端点（{@link Protocol#clientEndpoints}）
     * → {@link ApiRoute}（持该入口配置，委托本类过程方法），尾挂 {@code /*} 兜底
     * （静态资源 → 404）。routesLoadedAtMillis 用配置装载时刻（ConfigCenter 持有），
     * 路由表重建不刷新它——anthropic /v1/models 的列表稳定性以配置换代为准。
     */
    private Router build(FerryConfig config) {
        Router table = new Router();
        this.routesLoadedAtMillis = configCenter.loadedAtMillis();
        for (ModelApiConfig api : config.modelApis()) {
            ApiRoute route = new ApiRoute(api);
            String prefix = api.basePath();
            for (String endpoint : Protocol.clientEndpoints(api.protocol())) {
                table.route(prefix + endpoint, route);
            }
        }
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
            apiHeaderComplete(api, request);
        }

        @Override
        public void handle(Context ctx) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void handle(Context ctx, CompletableFuture<Void> future) throws Throwable {
            apiBodyComplete(api, ctx, future);
        }

        @Override
        public void onClose(HttpEndpoint request) {
            onConnectionClosed(request);
        }
    }

    // ------------------------------------------------------------------ 入口：鉴权、预检、读体

    /**
     * 头阶段：鉴权裁决（{@link ApiKeyAuthorizer}）+ 端点预检，通过则装配异步读体
     * （Content-Length 已知且不超限时，body 收完后回调双参 handle）。
     */
    private void apiHeaderComplete(ModelApiConfig api, HttpEndpoint request) throws IOException {
        if (!apiKeyAuthorizer.authorize(api, request) || !precheck(api, request)) {
            return;
        }
        long contentLength = request.getContentLength();
        if (contentLength > 0 && contentLength <= MAX_BODY_SIZE && request.getUpgrade() == null) {
            request.setUpgrade(new AsyncBodyReadUpgrade(request, (int) contentLength));
        }
    }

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
                Responder.error(request, api.protocol(), 405, "method not allowed: " + request.getMethod(),
                        "invalid_request_error", "method_not_allowed");
            } else {
                Responder.json(request, 200,
                        anthropic ? api.anthropicModelsJson(routesLoadedAtMillis) : api.modelsJson());
            }
            return false;
        }
        if (!Protocol.clientEndpoints(api.protocol()).contains(endpoint)) {
            Responder.error(request, api.protocol(), 404, "unknown endpoint: " + endpoint,
                    "invalid_request_error", anthropic ? "not_found_error" : "unknown_endpoint");
            return false;
        }
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            Responder.error(request, api.protocol(), 405, "method not allowed: " + request.getMethod(),
                    "invalid_request_error", "method_not_allowed");
            return false;
        }
        String contentType = request.getHeader(HeaderName.CONTENT_TYPE);
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith(HeaderValue.ContentType.APPLICATION_JSON)) {
            Responder.error(request, api.protocol(), 415, "Content-Type must be application/json",
                    "invalid_request_error", "unsupported_media_type");
            return false;
        }
        if (request.getContentLength() > MAX_BODY_SIZE) {
            Responder.error(request, api.protocol(), 413,
                    "请求体过大: " + request.getContentLength() + " bytes，上限 " + MAX_BODY_SIZE,
                    "invalid_request_error", "request_too_large");
            return false;
        }
        return true;
    }

    /**
     * body 阶段：读体、解析、模型选路，交给 {@link #forward} 执行上游候选。
     */
    private void apiBodyComplete(ModelApiConfig api, Context ctx, CompletableFuture<Void> future) throws Throwable {
        HttpRequest request = ctx.Request;

        JSONObject payload;
        try {
            byte[] raw = readBody(request);
            if (raw.length == 0) {
                Responder.error(request, api.protocol(), 400, "请求体为空",
                        "invalid_request_error", "empty_body");
                future.complete(null);
                return;
            }
            payload = JSON.parseObject(new String(raw, UTF8));
            if (payload == null) {
                throw new IllegalArgumentException("请求体不是合法的 JSON 对象");
            }
        } catch (PayloadTooLargeException e) {
            Responder.error(request, api.protocol(), 413, e.getMessage(),
                    "invalid_request_error", "request_too_large");
            future.complete(null);
            return;
        } catch (RuntimeException e) {
            String message = e.getMessage() == null || e.getMessage().trim().isEmpty()
                    ? "请求体不是合法 JSON"
                    : e.getMessage();
            Responder.error(request, api.protocol(), 400, message, "invalid_request_error", "invalid_json");
            future.complete(null);
            return;
        } catch (IOException e) {
            Responder.error(request, api.protocol(), 400, "读取请求体失败: " + e.getMessage(),
                    "invalid_request_error", "body_read_error");
            future.complete(null);
            return;
        }

        String model = payload.getString("model");
        if (model == null || model.trim().isEmpty()) {
            Responder.error(request, api.protocol(), 400, "缺少 model 字段",
                    "invalid_request_error", "missing_model");
            future.complete(null);
            return;
        }

        List<RouteStrategy> candidates = planCandidates(api, model.trim());
        if (candidates.isEmpty()) {
            Responder.error(request, api.protocol(), 404,
                    "模型未配置: " + model + "（该入口下可用: " + api.exposedModels() + "）",
                    "invalid_request_error", "model_not_found");
            future.complete(null);
            return;
        }

        forward(request, future, candidates, payload,
                new RequestInfo(api.name(), model.trim(), clientKeyHash(api, request),
                        api.protocol(), endpointOf(api, request)));
    }

    // ------------------------------------------------------------------ 模型选路（纯配置决策）

    /**
     * 把公开模型名解析为不可变的有序候选计划：按权重选主候选、其余按权重降序排列，
     * 再追加去重后的显式 fallback。不触碰网络与运行时 Provider 资源
     * （{@code ModelApiConfig} 与 {@code RouteStrategy} 均为不可变快照值对象）。
     */
    private List<RouteStrategy> planCandidates(ModelApiConfig api, String requestModel) {
        ModelConfig model = api.model(requestModel);
        if (model == null) {
            return Collections.emptyList();
        }

        List<RouteStrategy> strategies = new ArrayList<RouteStrategy>(model.variants());

        // Choose one weighted primary; order remaining variants by descending weight.
        RouteStrategy primary = pickByWeight(strategies);
        strategies.remove(primary);
        strategies.sort((a, b) -> Integer.compare(b.weight(), a.weight()));
        strategies.add(0, primary);

        // Explicit fallbacks follow model variants in configuration order.
        Set<String> seen = new HashSet<String>();
        for (RouteStrategy strategy : strategies) {
            seen.add(candidateKey(strategy.provider(), normalizeModel(strategy.upstreamModel(), requestModel)));
        }
        for (FallbackConfig fallback : api.fallback()) {
            String upstreamModel = normalizeModel(fallback.model(), requestModel);
            if (seen.add(candidateKey(fallback.provider(), upstreamModel))) {
                strategies.add(new RouteStrategy(fallback.provider(), upstreamModel, 0));
            }
        }

        List<RouteStrategy> candidates = new ArrayList<RouteStrategy>(strategies.size());
        for (RouteStrategy strategy : strategies) {
            candidates.add(new RouteStrategy(strategy.provider(),
                    normalizeModel(strategy.upstreamModel(), requestModel), strategy.weight()));
        }
        return Collections.unmodifiableList(candidates);
    }

    private static String normalizeModel(String configuredModel, String requestModel) {
        return configuredModel == null || configuredModel.trim().isEmpty() ? requestModel : configuredModel;
    }

    private static String candidateKey(String provider, String model) {
        return provider.length() + ":" + provider + model;
    }

    private static RouteStrategy pickByWeight(List<RouteStrategy> strategies) {
        long total = 0;
        for (RouteStrategy strategy : strategies) {
            total += Math.max(0, strategy.weight());
        }
        if (total <= 0) {
            return strategies.get(0);
        }
        long hit = ThreadLocalRandom.current().nextLong(total);
        for (RouteStrategy strategy : strategies) {
            hit -= Math.max(0, strategy.weight());
            if (hit < 0) {
                return strategy;
            }
        }
        return strategies.get(0);
    }

    /**
     * 消费者归因指纹：入口启用鉴权才有（hash 过的 key，拿不回原文）。
     */
    private String clientKeyHash(ModelApiConfig api, HttpRequest request) {
        if (!api.authEnabled()) {
            return null;
        }
        return KeyHasher.hash(KeyHasher.bearer(request.getHeader(HeaderName.AUTHORIZATION)));
    }

    private String endpointOf(ModelApiConfig api, HttpRequest request) {
        String endpoint = api.strip(request.getRequestURI());
        return endpoint != null && endpoint.startsWith("/") ? endpoint : request.getRequestURI();
    }

    private static final class PayloadTooLargeException extends IllegalArgumentException {
        private PayloadTooLargeException(String message) {
            super(message);
        }
    }

    private static byte[] readBody(HttpRequest request) throws IOException {
        int max = MAX_BODY_SIZE;
        long contentLength = request.getContentLength();
        BodyInputStream in = request.getInputStream();
        if (contentLength > max) {
            throw new PayloadTooLargeException("请求体过大: " + contentLength + " bytes，上限 " + max);
        }
        if (contentLength > 0) {
            byte[] buf = new byte[(int) contentLength];
            int offset = 0;
            while (offset < buf.length) {
                int read = in.read(buf, offset, buf.length - offset);
                if (read < 0) {
                    break;
                }
                offset += read;
            }
            if (offset == buf.length) {
                return buf;
            }
            byte[] smaller = new byte[offset];
            System.arraycopy(buf, 0, smaller, 0, offset);
            return smaller;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        byte[] buf = new byte[4096];
        int read;
        while ((read = in.read(buf)) > 0) {
            out.write(buf, 0, read);
            if (out.size() > max) {
                throw new PayloadTooLargeException("请求体过大，上限 " + max);
            }
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------ 上游执行

    /**
     * Executes the ordered provider candidates for this request.
     *
     * @param info request attribution: api / model / keyHash / 客户端协议与端点
     */
    private void forward(HttpRequest request, CompletableFuture<Void> future,
                         List<RouteStrategy> candidates, JSONObject payload, RequestInfo info) {
        if (providerRegistry == null || !providerRegistry.isReady()) {
            writeGatewayError(request, future, 503, "gateway not ready", info.clientProtocol());
            return;
        }
        if (candidates == null || candidates.isEmpty()) {
            writeGatewayError(request, future, 502, "no provider candidates", info.clientProtocol());
            return;
        }
        ForwardContext forwardContext = new ForwardContext(request, payload, future, info, System.nanoTime());
        inflight.put(request, forwardContext);
        if (usageMetrics != null) {
            usageMetrics.requestStarted(info.api(), info.model(), info.keyHash());
        }
        try {
            attempt(forwardContext, candidates, 0);
        } catch (Throwable error) {
            writeFailure(forwardContext, 502, "unable to start provider request");
        }
    }

    /**
     * 推进到第 index 个候选。索引到尾 = 候选耗尽；候选缺失（配置换代窗口）跳过。
     */
    private void attempt(ForwardContext ctx, List<RouteStrategy> candidates, int index) {
        if (ctx.finished.get()) {
            return;
        }
        if (index >= candidates.size()) {
            writeFailure(ctx, 502, "all provider candidates failed");
            return;
        }

        RouteStrategy route = candidates.get(index);
        ProviderConnection connection = providerRegistry.connection(route.provider());
        if (connection == null) {
            attempt(ctx, candidates, index + 1);
            return;
        }
        // 终态归因维度：改写候选 = 指定的上游模型名；透传候选 = 公开模型名。
        // 在协议接线之前登记——上游请求发出前就要可供记账（早夭路径也归因正确）
        ctx.attemptService(route.provider(), effectiveUpstreamModel(route, ctx));
        if (!ctx.bindAttempt(connection)) {
            // 请求已终态（如客户端断连抢先收口）；这次调用没有 acquire，无需清理
            return;
        }

        final int generation = ctx.nextGeneration();
        final boolean streaming = Boolean.TRUE.equals(ctx.payload.getBoolean("stream"));
        final String upstreamProtocol = connection.service().protocol();
        final boolean cross = Wire.crossProtocol(ctx.info.clientProtocol(), upstreamProtocol);

        // 协议接线与请求体转换都可能明确失败（无对应端点 / 语义不可映射）——
        // 这类失败与上游无关：跳过该候选，全部不可用时回 400 说明原因。
        final String upstreamEndpoint;
        final JSONObject outgoing;
        try {
            upstreamEndpoint = Wire.upstreamEndpoint(ctx.info.clientProtocol(), ctx.info.clientEndpoint(), upstreamProtocol);
            outgoing = outgoingPayload(ctx, ctx.info, route, cross);
        } catch (ConversionException e) {
            skipCandidate(ctx, candidates, index, generation, connection, e);
            return;
        } catch (IllegalArgumentException e) {
            // Wire 的端点无映射：与语义不可转换同等待遇
            skipCandidate(ctx, candidates, index, generation, connection, new ConversionException(e.getMessage()));
            return;
        }

        new CandidateAttempt(ctx, candidates, index, generation, connection, streaming, cross)
                .submit(upstreamEndpoint, outgoing);
    }

    /**
     * 候选在"没有发出上游请求"时就被跳过（端点无映射 / 请求体语义不可转换）。
     * 跳过后继续下一个候选；一个可用的都没有时回 400——这是"请求无法被网关表达"，
     * 不是上游故障。
     */
    private void skipCandidate(ForwardContext ctx, List<RouteStrategy> candidates, int index,
                               int generation, ProviderConnection connection, ConversionException error) {
        if (!ctx.isCurrent(generation)) {
            return;
        }
        LOGGER.warn("Skip candidate " + candidates.get(index).provider() + ": " + error.getMessage());
        ctx.releaseAttempt(connection);
        if (index + 1 < candidates.size()) {
            attempt(ctx, candidates, index + 1);
        } else {
            writeFailure(ctx, 400, "请求无法适配到任何候选上游: " + error.getMessage());
        }
    }

    /**
     * 该候选发往上游的模型名（计费/归因维度）：改写 = 指定名；透传 = 请求体 model
     * （与 {@link #outgoingPayload} 的取值口径一致）。
     */
    private static String effectiveUpstreamModel(RouteStrategy route, ForwardContext ctx) {
        String upstreamModel = route.upstreamModel();
        if (upstreamModel == null || upstreamModel.trim().isEmpty()) {
            upstreamModel = ctx.payload.getString("model");
        }
        return upstreamModel == null ? "" : upstreamModel;
    }

    /**
     * 本次候选要发给上游的请求体：同协议 → 原载荷改写 model 字段（未知字段透传）；
     * 跨协议 → {@link MessageConverter} 语义转换（转换结果按"上游模型名"缓存——
     * 同名上游模型的转换在多个候选间只算一次；不同名各转各的）。
     */
    private static JSONObject outgoingPayload(ForwardContext ctx, RequestInfo info,
                                              RouteStrategy route, boolean cross) {
        String upstreamModel = route.upstreamModel();
        if (upstreamModel == null || upstreamModel.trim().isEmpty()) {
            upstreamModel = ctx.payload.getString("model");
        }
        if (!cross) {
            JSONObject outgoing = JSON.parseObject(ctx.payload.toJSONString());
            outgoing.put("model", upstreamModel);
            return outgoing;
        }
        final JSONObject source = ctx.payload;
        final String model = upstreamModel;
        return ctx.convertedPayload(model, new java.util.function.Function<String, JSONObject>() {
            @Override
            public JSONObject apply(String key) {
                return Protocol.isAnthropic(info.clientProtocol())
                        ? MessageConverter.openAiRequestFromAnthropic(source, key)
                        : MessageConverter.anthropicRequestFromOpenAi(source, key);
            }
        });
    }

    /**
     * Retryable upstream statuses: transient failures (5xx, 429, 408) and
     * authentication failures (401) — the latter enables credential-level
     * failover: when one provider's API key is invalid/expired, try the next
     * provider which may still have working credentials.
     * <p>
     * 重试到最后一个候选时，条件 {@code index + 1 < candidates.size()} 为 false，
     * 该候选的原始响应（含 401）直接透传给客户端——不需要额外的状态追踪。
     */
    private static boolean retryableStatus(int status) {
        return status == 401 || status == 408 || status == 429 || (status >= 500 && status < 600);
    }

    /**
     * 一次候选尝试的全部回调状态。持有它的是 Feat HttpClient 的回调闭包——
     * 响应在 IO 线程上随时到达，这里的每个字段都活在请求的 generation 里：
     * {@link #onResponseHeader} 先到（可切换），之后 body 分流
     * （流式 {@link #streamBody} / 缓冲 {@link #bufferBody}），异常统一走 {@link #fail}。
     */
    private final class CandidateAttempt {
        final ForwardContext ctx;
        final List<RouteStrategy> candidates;
        final int index;
        final RouteStrategy route;
        final ProviderConnection connection;
        final int generation;
        final boolean streaming;
        /** 跨协议（请求体已转换，响应体也要转换）。 */
        final boolean cross;
        /** 流式方向的事件翻译器（非流式为 null）。 */
        final StreamRelay relay;
        /**
         * 响应体缓冲（非流式与错误体路径）。流式请求收到非 2xx 响应时也走
         * {@link #bufferBody}（错误体没有事件流语义）——惰性分配，两条路径共用。
         */
        private ByteArrayOutputStream buffered;
        /** 响应头是否已写给客户端（每个请求至多一次；写头即算响应开始）。 */
        final AtomicBoolean responseHeadersPrepared = new AtomicBoolean();

        CandidateAttempt(ForwardContext ctx, List<RouteStrategy> candidates, int index,
                         int generation, ProviderConnection connection, boolean streaming, boolean cross) {
            this.ctx = ctx;
            this.candidates = candidates;
            this.index = index;
            this.route = candidates.get(index);
            this.connection = connection;
            this.generation = generation;
            this.streaming = streaming;
            this.cross = cross;
            this.relay = streaming
                    ? StreamRelay.create(ctx.info.clientProtocol(),
                            connection.service().protocol(), ctx.info.model())
                    : null;
            this.buffered = streaming ? null : new ByteArrayOutputStream(1024);        }

        void submit(String upstreamEndpoint, JSONObject outgoing) {
            HttpRest rest = null;
            try {
                HttpPost post = connection.client(upstreamEndpoint);
                rest = post.postJson(outgoing)
                        .onResponseHeader(this::onResponseHeader)
                        .onResponseBody(this::onBody)
                        .onFailure(this::fail);
                if (!ctx.attachRest(generation, rest) || !ctx.isCurrent(generation)) {
                    closeRest(rest);
                    ctx.releaseAttempt(connection);
                    return;
                }
                rest.submit();
            } catch (Throwable error) {
                if (rest != null) {
                    closeRest(rest);
                }
                fail(error);
            }
        }

        /**
         * 上游响应头到达：可重试状态码（且后面还有候选）→ 记账 + 释放连接 + 切换；
         * 否则进入 body 阶段（最后一个候选的错误响应原样透传，不需要状态追踪）。
         */
        void onResponseHeader(HttpResponse response) {
            if (!ctx.isCurrent(generation)) {
                return;
            }
            int status = response.statusCode();
            if (retryableStatus(status) && index + 1 < candidates.size()) {
                LOGGER.info("Upstream " + route.provider() + " returned " + status + "; trying next candidate");
                recordUpstreamFailure(ctx, route.provider(), true);
                ctx.releaseAttempt(connection);
                HttpRest current = ctx.restSnapshot();
                attempt(ctx, candidates, index + 1);
                closeRest(current);
            }
        }

        void onBody(HttpResponse response, byte[] bytes, boolean end) {
            if (!ctx.isCurrent(generation)) {
                return;
            }
            try {
                if (streaming && response.statusCode() >= 200 && response.statusCode() < 300) {
                    streamBody(response, bytes, end);
                } else {
                    bufferBody(response, bytes, end);
                }
            } catch (Throwable error) {
                fail(error);
            }
        }

        // ------------------------------------------------------------------ 流式

        /**
         * 流式 body：逐段过 {@link StreamRelay}（透传方向旁路解析、转换方向逐事件翻译），
         * 翻译产物立即写给客户端（首个字节前补响应头）；结束时补尾帧与 usage，
         * 然后 {@code finish} 收口。
         */
        private void streamBody(HttpResponse response, byte[] bytes, boolean end) throws IOException {
            if (bytes != null && bytes.length > 0) {
                byte[] out = relay.accept(bytes);
                prepareDownstream(response);
                // A write attempt may commit the response even when it throws.
                ctx.responseStarted = true;
                if (out.length > 0) {
                    writeDownstream(out);
                }
            }
            if (end) {
                prepareDownstream(response);
                byte[] tail = relay.finish();
                if (tail.length > 0) {
                    ctx.responseStarted = true;
                    writeDownstream(tail);
                }
                long[] usage = relay.usage();
                if (usage != null) {
                    ctx.usageTokens(usage[0], usage[1], usage[2], usage[3]);
                }
                finish(ctx);
            }
        }

        // ------------------------------------------------------------------ 缓冲

        /**
         * 非流式 body：整包缓冲（上限 {@code MAX_RELAY_BODY}），收完提取 usage、
         * （跨协议时）整体转换，再一次性写给客户端。错误响应与流式分叉——
         * 状态码非 2xx 的"流式"请求也走这里（错误体没有事件流语义）。
         */
        private void bufferBody(HttpResponse response, byte[] bytes, boolean end) throws IOException {
            if (bytes != null && bytes.length > 0) {
                if (buffered == null) {
                    // 流式请求的错误体路径（状态码非 2xx）：构造时只建了 relay。
                    buffered = new ByteArrayOutputStream(Math.max(1024, bytes.length));
                }
                if (buffered.size() + bytes.length > MAX_RELAY_BODY) {
                    throw new IOException("upstream response exceeds " + MAX_RELAY_BODY + " bytes");
                }
                buffered.write(bytes);
            }
            if (!end) {
                return;
            }
            byte[] body = buffered == null ? new byte[0] : buffered.toByteArray();
            // usage 从上游原始响应提取（UsageJson 兼容两种协议字段名），
            // 必须在跨协议转换之前做：转换后的 body 不再是上游原生形状
            long[] usage = UsageJson.parse(body);
            if (usage != null) {
                ctx.usageTokens(usage[0], usage[1], usage[2], usage[3]);
            }
            if (cross) {
                body = MessageConverter.convertResponse(ctx.info.model(), connection.service().protocol(),
                        body, response.statusCode());
            }
            prepareDownstream(response);
            if (body.length > 0) {
                ctx.responseStarted = true;
                writeDownstream(body);
            }
            finish(ctx);
        }

        // ------------------------------------------------------------------ 共用

        /**
         * 响应头写给客户端（每个请求至多一次）。同时登记终态状态码与首字时间。
         */
        private void prepareDownstream(HttpResponse response) {
            if (!responseHeadersPrepared.compareAndSet(false, true)) {
                return;
            }
            ctx.responseSubmitted(response.statusCode());
            tech.smartboot.feat.core.server.HttpResponse downstream = ctx.request.getResponse();
            downstream.setHttpStatus(response.statusCode(),
                    response.getReasonPhrase() == null ? "Upstream" : response.getReasonPhrase());
            Set<String> excluded = new HashSet<String>(HOP_BY_HOP);
            excluded.add(STRIP_AFTER_UPSTREAM_DECOMPRESSION);
            // RFC 9110: Connection may nominate additional hop-by-hop fields.
            String connection = response.getHeader("Connection");
            if (connection != null) {
                for (String token : connection.split(",")) {
                    String header = token.trim().toLowerCase(Locale.ROOT);
                    if (!header.isEmpty()) {
                        excluded.add(header);
                    }
                }
            }
            Collection<String> names = response.getHeaderNames();
            for (String name : names) {
                if (name == null || excluded.contains(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                Collection<String> values = response.getHeaders(name);
                if (values == null || values.isEmpty()) {
                    continue;
                }
                boolean first = true;
                for (String value : values) {
                    if (value == null) {
                        continue;
                    }
                    if (first) {
                        downstream.setHeader(name, value);
                        first = false;
                    } else {
                        downstream.addHeader(name, value);
                    }
                }
            }
        }

        /**
         * 每个写出动作：计入字节数并 flush（流式分段的实时性靠它）。
         */
        private void writeDownstream(byte[] bytes) throws IOException {
            ctx.bytesOut.addAndGet(bytes.length);
            ctx.request.getResponse().write(bytes);
            ctx.request.getResponse().getOutputStream().flush();
        }

        /**
         * 本候选的失败收尾（网络错误 / 转换错误 / 写出失败），按
         * {@code failAttempt} 的语义处理（响应已开始则补中断帧后收口，
         * 否则切换下一候选或 502）。
         */
        void fail(Throwable error) {
            if (!ctx.isCurrent(generation)) {
                return;
            }
            LOGGER.warn("Provider request failed: " + error, error);
            if (ctx.responseStarted) {
                if (streaming) {
                    try {
                        writeDownstream(Responder.interruptionFrame(ctx.info.clientProtocol()));
                    } catch (Throwable ignored) {
                        // The downstream may have disconnected while the error frame was written.
                    }
                }
                // The downstream response has started; switching providers would corrupt it.
                finish(ctx);
                return;
            }
            recordUpstreamFailure(ctx, route.provider(), index + 1 < candidates.size());
            if (index + 1 < candidates.size()) {
                HttpRest failedRest = ctx.restSnapshot();
                ctx.releaseAttempt(connection);
                attempt(ctx, candidates, index + 1);
                closeRest(failedRest);
            } else {
                writeFailure(ctx, 502, "upstream request failed");
            }
        }
    }

    // ------------------------------------------------------------------ 终态与记账

    /**
     * 出错候选归因 + 切换计数。switched 为 false 表示这是最后一个候选（不再切换）。
     */
    private void recordUpstreamFailure(ForwardContext ctx, String failedService, boolean switched) {
        if (usageMetrics != null) {
            usageMetrics.upstreamAttemptFailed(ctx.info.api(), ctx.info.model(), failedService);
            if (switched) {
                usageMetrics.retrySwitch(ctx.info.api(), ctx.info.model(), failedService);
            }
        }
    }

    /**
     * 每请求恰好一次的终态记账：指标 + 一行访问日志。
     * 调用方必须已通过 {@code finished} CAS 拿到唯一收口权（或尚未创建 ctx 的早退路径不经过这里）。
     */
    private void recordCompletion(ForwardContext ctx) {
        ctx.releaseBound();
        RequestOutcome outcome = new RequestOutcome(ctx.info.api(), ctx.info.model(), ctx.info.keyHash(),
                ctx.currentService(), ctx.upstreamModel(), ctx.finalStatus(), ctx.durationMs(),
                ctx.firstByteMs(), ctx.bytesOut.get(), ctx.promptTokens(), ctx.completionTokens(),
                ctx.cacheWriteTokens(), ctx.cacheReadTokens());
        if (usageMetrics != null) {
            usageMetrics.requestCompleted(outcome);
        }
        LOGGER.info("access: api=" + outcome.api + " model=" + outcome.model
                + " key=" + (outcome.keyHash == null ? "-" : outcome.keyHash)
                + " path=" + ctx.request.getRequestURI()
                + " status=" + outcome.status
                + " service=" + (outcome.service == null ? UsageMetrics.GATEWAY_ROW : outcome.service)
                + " attempts=" + ctx.attempts()
                + " durationMs=" + outcome.durationMs
                + " firstByteMs=" + (outcome.firstByteMs == null ? "-" : outcome.firstByteMs)
                + " bytesOut=" + outcome.bytesOut
                + " tokens=" + (outcome.promptTokens == null ? "-" : outcome.promptTokens + "/" + outcome.completionTokens));
    }

    private void writeFailure(ForwardContext ctx, int status, String message) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        inflight.remove(ctx.request, ctx);
        closeRest(ctx.rest);
        ctx.gatewayStatus(status);
        try {
            recordCompletion(ctx);
        } finally {
            try {
                Responder.gatewayError(ctx.request, ctx.info.clientProtocol(), status, message);
            } catch (Throwable error) {
                LOGGER.warn("Unable to write gateway error response: " + error);
            } finally {
                ctx.future.complete(null);
            }
        }
    }

    private void finish(ForwardContext ctx) {
        if (!ctx.finished.compareAndSet(false, true)) {
            return;
        }
        inflight.remove(ctx.request, ctx);
        closeRest(ctx.rest);
        try {
            recordCompletion(ctx);
        } catch (Throwable error) {
            LOGGER.warn("Unable to record completion: " + error);
        }
        try {
            ctx.request.getResponse().close();
        } catch (Throwable error) {
            LOGGER.warn("Unable to close downstream response: " + error);
        } finally {
            ctx.future.complete(null);
        }
    }

    private static void closeRest(HttpRest rest) {
        if (rest == null) {
            return;
        }
        try {
            rest.close();
        } catch (Throwable ignored) {
            // Best-effort cancellation/cleanup.
        }
    }

    private void writeGatewayError(HttpRequest request, CompletableFuture<Void> future,
                                   int status, String message, String clientProtocol) {
        try {
            Responder.gatewayError(request, clientProtocol, status, message);
        } finally {
            future.complete(null);
        }
    }

    // ------------------------------------------------------------------ 连接与进程生命周期

    /**
     * Called when the downstream connection closes. Closing the active HttpRest
     * cancels the in-flight upstream exchange; no response future is completed
     * for a connection that no longer exists.
     */
    private void onConnectionClosed(HttpEndpoint request) {
        ForwardContext ctx = inflight.remove(request);
        if (ctx == null) {
            return;
        }
        if (ctx.acquire()) {
            closeRest(ctx.restSnapshot());
            // 客户端不要答案了：终态记 499（nginx 同款约定），指标不留悬挂的 inFlight。
            // 即使响应已开始（如流式中途断连）也记 499——客户端没拿到完整答案。
            ctx.gatewayStatus(CLIENT_CLOSED);
            recordCompletion(ctx);
        }
    }

    /**
     * Cancels every in-flight upstream exchange. Used on process shutdown so
     * in-flight requests are not abandoned silently.
     */
    private void cancelAllInflight() {
        List<ForwardContext> pending = new ArrayList<ForwardContext>(inflight.values());
        for (ForwardContext ctx : pending) {
            if (inflight.remove(ctx.request, ctx) && ctx.acquire()) {
                closeRest(ctx.restSnapshot());
                if (!ctx.responseStarted) {
                    try {
                        ctx.gatewayStatus(503);
                        Responder.gatewayError(ctx.request, ctx.info.clientProtocol(), 503, "gateway shutting down");
                    } catch (Throwable ignored) {
                        // Downstream may already be gone.
                    }
                }
                try {
                    recordCompletion(ctx);
                } catch (Throwable ignored) {
                    // Metrics must not block shutdown.
                }
                try {
                    ctx.future.complete(null);
                } catch (Throwable ignored) {
                    // Future may already be completed.
                }
            }
        }
    }

    /**
     * Controller shutdown: cancel in-flight requests. Order caveat: Controller
     * units run at order=127, after ProviderRegistry(100) has closed the
     * upstream IO pool — see class javadoc.
     */
    @PreDestroy
    public void destroy() {
        cancelAllInflight();
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setConfigCenter(ConfigCenter configCenter) {
        this.configCenter = configCenter;
    }

    public void setProviderRegistry(ProviderRegistry providerRegistry) {
        this.providerRegistry = providerRegistry;
    }

    public void setApiKeyAuthorizer(ApiKeyAuthorizer apiKeyAuthorizer) {
        this.apiKeyAuthorizer = apiKeyAuthorizer;
    }

    public void setUsageMetrics(UsageMetrics usageMetrics) {
        this.usageMetrics = usageMetrics;
    }
}

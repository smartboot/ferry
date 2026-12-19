/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller.admin;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Bean;
import tech.smartboot.feat.cloud.annotation.PostConstruct;
import tech.smartboot.feat.cloud.annotation.PreDestroy;
import tech.smartboot.feat.core.client.HttpClient;
import tech.smartboot.feat.core.client.HttpResponse;
import tech.smartboot.feat.core.client.HttpRest;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.feat.core.common.logging.Logger;
import tech.smartboot.feat.core.common.logging.LoggerFactory;
import tech.smartboot.ferry.security.Crypto;
import tech.smartboot.ferry.persistence.entity.GatewayInstanceDO;
import tech.smartboot.ferry.persistence.mapper.GatewayInstanceMapper;

import java.io.IOException;
import java.nio.channels.AsynchronousChannelGroup;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 网关实例纳管的探测服务：管理台主动调各实例的管理端点。
 * <ul>
 *   <li>{@code GET {base-url}/admin/status}——探活 + 拉取运行状态（ready/uptime/入口数…）</li>
 * </ul>
 * 远端 {@code /admin} 面只认登录会话（Bearer 不放行）：探测先以管理密钥调远端
 * {@code POST /login} 换 {@code FEAT_SESSION} Cookie，再带 Cookie 访问
 * （{@link #login}）。CRUD 透传（{@link #relay}）走远端 {@code /api/v1} 面，该面
 * 优先认 {@code Authorization: Bearer <admin-key>}（与被纳管网关自身的管理面密钥
 * 同一把），无需会话。
 * <p>
 * 做成独立 {@code @Bean} 的原因与 {@code ConfigRefresher} 相同：后台轮询需要生命周期
 * （{@code @PostConstruct} 起调度线程、{@code @PreDestroy} 收尾），而 Controller 实例
 * 不进 Bean 容器。order=140：晚于 ConfigRefresher(130)，装配时 Mapper 已就位。
 * <p>
 * 定时任务：Feat 无内置调度器（官方文档口径），用 JDK {@link ScheduledExecutorService}
 * 每 30s 全量轮询一遍全部登记实例（管理面低频路径可接受）。轮询线程与 IO 线程组
 * 都归本 Bean 所有，关闭时一并释放。
 * <p>
 * YAML 模式（{@code gatewayInstanceMapper} 为 null）下轮询空转、探测端点由 Controller 层
 * 统一报 409——纳管登记本身就是 DB 数据。
 */
@Bean(value = "gatewayProber", order = 140)
public final class GatewayProber {

    private static final Logger LOGGER = LoggerFactory.getLogger(GatewayProber.class);

    /** 探活周期：管理面状态不需要秒级新鲜度 */
    static final long PROBE_INTERVAL_SECONDS = 30;
    /** 单次探测的等待上限（连接超时 3s + 读等待） */
    private static final long PROBE_TIMEOUT_SECONDS = 10;
    /** CRUD 透传的等待上限（远端写路径会触发它自己的热更新） */
    private static final long RELAY_TIMEOUT_SECONDS = 30;
    private static final int CONNECT_TIMEOUT_MS = 3000;

    /**
     * DB 模式注入；YAML 模式为 null。
     * 字段名必须与 MyBatis 集成注册的 Bean 名一致（按接口类名推导为
     * "gatewayInstanceMapper"）——feat-cloud 的 @Autowired 按字段名解析，没有按类型回退。
     */
    @Autowired
    private GatewayInstanceMapper gatewayInstanceMapper;

    /** 探测回写走独立会话——轮询线程与管理面请求线程各自提交，互不共享未提交状态 */
    @Autowired
    private SqlSessionFactory sessionFactory;

    private ScheduledExecutorService scheduler;
    private AsynchronousChannelGroup channelGroup;
    private ExecutorService ioExecutor;

    @PostConstruct
    public void init() {
        ioExecutor = Executors.newFixedThreadPool(2, new ThreadFactory() {
            private final AtomicInteger sequence = new AtomicInteger();

            @Override
            public Thread newThread(Runnable task) {
                Thread thread = new Thread(task, "ferry-prober-io-" + sequence.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            }
        });
        try {
            channelGroup = AsynchronousChannelGroup.withThreadPool(ioExecutor);
        } catch (IOException e) {
            ioExecutor.shutdownNow();
            ioExecutor = null;
            throw new IllegalStateException("创建实例探测 IO 线程组失败", e);
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable task) {
                Thread thread = new Thread(task, "ferry-gateway-prober");
                thread.setDaemon(true);
                return thread;
            }
        });
        // 启动 10s 后开始第一轮（让位给启动期的建池/建表），之后固定延迟轮询
        scheduler.scheduleWithFixedDelay(this::pollAll, 10, PROBE_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void destroy() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        if (channelGroup != null) {
            try {
                channelGroup.shutdownNow();
            } catch (IOException ignored) {
                // ioExecutor 也会在下面关闭
            }
        }
        if (ioExecutor != null) {
            ioExecutor.shutdownNow();
        }
    }

    /**
     * 后台轮询：全量探测启用中的实例。单实例失败只记探测结果，不影响其余实例；
     * 整轮异常只打日志——轮询线程吞异常会静默停摆（ScheduledExecutorService 语义）。
     */
    void pollAll() {
        try {
            if (gatewayInstanceMapper == null) {
                return;
            }
            for (GatewayInstanceDO instance : gatewayInstanceMapper.selectAll()) {
                try {
                    probe(instance);
                } catch (Throwable e) {
                    LOGGER.warn("probe instance " + instance.getName() + " failed: " + e);
                }
            }
        } catch (Throwable e) {
            LOGGER.warn("gateway poll round failed: " + e);
        }
    }

    /**
     * 探测一个实例：调用 {@code GET /admin/status}，结果（含失败原因）写回 DB 的
     * last_probe_* 列并反映在传入实体上。调用方负责传入的实体是最新登记信息。
     * <p>
     * 同步阻塞至多 {@value #PROBE_TIMEOUT_SECONDS}s（后台轮询与登记后的即时探测都是
     * 低频路径，可接受）。
     */
    public void probe(GatewayInstanceDO instance) {
        String adminKey = Crypto.decrypt(instance.getAdminKeyEncrypted());
        ProbeOutcome outcome = call(instance.getBaseUrl(), adminKey, "/admin/status", PROBE_TIMEOUT_SECONDS);
        if (outcome.ok) {
            // 探测成功才算拿到可信的远端状态快照
            instance.setLastProbeOk(Boolean.TRUE);
            instance.setLastProbeError(null);
            instance.setRemoteStatus(outcome.body);
        } else {
            instance.setLastProbeOk(Boolean.FALSE);
            instance.setLastProbeError(outcome.error);
            instance.setRemoteStatus(null);
        }
        instance.setLastProbeAt(java.time.OffsetDateTime.now());
        persistProbe(instance);
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 管理台 → 被纳管网关的 CRUD 透传（管理台页面的"网关作用域"远端数据源）。
     * <p>
     * 转发任意 {@code /api/v1} 子路径的 JSON 请求：成功（200）返回远端响应原文；
     * 远端返回非 200 抛 {@link RelayRemoteException}（携带远端状态码与错误页正文摘要），
     * 连接失败/超时抛普通 RuntimeException——调用方按两种语义分别映射。
     * <p>
     * 路径白名单在 Controller 层（本方法不重复校验——它是同包内部入口）。
     */
    public String relay(GatewayInstanceDO instance, String method, String path, JSONObject body) {
        String adminKey = Crypto.decrypt(instance.getAdminKeyEncrypted());
        HttpClient client = new HttpClient(instance.getBaseUrl());
        client.options().group(channelGroup);
        client.options().connectTimeout(CONNECT_TIMEOUT_MS);
        client.options().idleTimeout((int) TimeUnit.SECONDS.toMillis(RELAY_TIMEOUT_SECONDS));
        try {
            HttpResponse response;
            if ("GET".equals(method)) {
                response = client.get(path)
                        .header(header -> {
                            if (adminKey != null && !adminKey.isEmpty()) {
                                header.set("Authorization", "Bearer " + adminKey);
                            }
                        })
                        .submit()
                        .get(RELAY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } else {
                HttpRest rest = client.rest(method, path)
                        .header(header -> {
                            if (adminKey != null && !adminKey.isEmpty()) {
                                header.set("Authorization", "Bearer " + adminKey);
                            }
                        });
                if (body != null) {
                    // 有 body 时必须先声明 Content-Type 再写 body——body 写入即提交请求，
                    // 提交后再改头会报 "http request has been commit"
                    rest.header(header -> header.set("Content-Type", "application/json"));
                    // postJson 语义（序列化 + Content-Type）在 HttpPost 上，rest 用 body 原始写等价实现
                    final byte[] payload = body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    rest.body(requestBody -> requestBody.write(payload));
                }
                response = rest.submit().get(RELAY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
            int code = response.statusCode();
            String responseBody = response.body();
            if (code == 200) {
                return responseBody;
            }
            throw new RelayRemoteException(code, "HTTP " + code + ": " + truncate(responseBody));
        } catch (TimeoutException e) {
            throw new IllegalStateException("转发超时（" + RELAY_TIMEOUT_SECONDS + "s）: " + path);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("转发被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException("连接失败: " + cause.getMessage());
        } catch (RelayRemoteException e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("转发异常: " + e.getMessage());
        } finally {
            try {
                client.close();
            } catch (Throwable ignored) {
                // 关闭失败不影响结果上报
            }
        }
    }

    /**
     * 按网关 ID 透传一次资源请求（{@code /api/v1/*} 各 CRUD Controller 的"网关作用域"入口）。
     * <p>
     * 本网关与被纳管网关共用同一套资源接口：请求多带一个 {@code gatewayId}（GET/DELETE 从
     * 查询串绑定，POST/PUT 从 JSON body 绑定——与 Feat 参数绑定的两个来源一一对应）。
     * Controller 方法里 {@code gatewayId != null} 即调这里，null 走本地。
     * <p>
     * 转发前剥离 body 里的 {@code gatewayId} 字段：远端方法同样声明了该参数，不剥会被
     * 远端当成"再转发一次"造成递归。错误语义与原 relay 端点一致：实例不存在 404、
     * YAML 模式 409、远端业务错误按远端状态码原样回传、连接失败 502。
     *
     * @param method HTTP 方法（GET/POST/PUT/DELETE）
     * @param path   远端资源路径（含查询串，不含 gatewayId）
     * @param body   写请求的 JSON body（无 body 传 null；其中的 gatewayId 会被剥离）
     * @return 远端 200 响应解析出的 JSON
     */
    public JSONObject relayJson(long gatewayId, String method, String path, JSONObject body) {
        if (gatewayInstanceMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        GatewayInstanceDO instance = gatewayInstanceMapper.selectById(gatewayId);
        if (instance == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "网关实例不存在: " + gatewayId);
        }
        JSONObject forwarded = body;
        if (body != null && body.containsKey("gatewayId")) {
            forwarded = new JSONObject();
            forwarded.putAll(body);
            forwarded.remove("gatewayId");
        }
        String remoteBody;
        try {
            remoteBody = relay(instance, method, path, forwarded);
        } catch (RelayRemoteException e) {
            // 远端业务错误（404 资源不存在 / 409 冲突 / 400 校验失败…）：按远端状态码原样回传
            throw new HttpException(HttpStatus.valueOf(e.remoteStatus()),
                    "[" + instance.getName() + "] " + e.getMessage());
        } catch (RuntimeException e) {
            // 连接失败/超时：实例不可达语义 502
            throw new HttpException(HttpStatus.BAD_GATEWAY,
                    "实例 " + instance.getName() + " 不可达: " + e.getMessage());
        }
        try {
            return JSON.parseObject(remoteBody);
        } catch (RuntimeException e) {
            throw new HttpException(HttpStatus.INTERNAL_SERVER_ERROR, "远端响应不是 JSON: " + remoteBody);
        }
    }


    /** 远端返回非 200：调用方应按远端状态码回传（而不是一律 502） */
    public static final class RelayRemoteException extends RuntimeException {        private final int remoteStatus;

        RelayRemoteException(int remoteStatus, String message) {
            super(message);
            this.remoteStatus = remoteStatus;
        }

        public int remoteStatus() {
            return remoteStatus;
        }
    }

    /** 一次 OpenAPI 调用的结果：二选一（ok 时 body 为远端响应原文） */
    private static final class ProbeOutcome {
        final boolean ok;
        final String body;
        final String error;

        ProbeOutcome(boolean ok, String body, String error) {
            this.ok = ok;
            this.body = body;
            this.error = error;
        }
    }

    /**
     * 调用远端网关管理端点：先 {@link #login} 换会话 Cookie，再 GET 目标路径。
     * 每调用一次临时建一个 {@code HttpClient}（探测 30s 一轮，
     * 没必要为每个实例长驻连接池），共享本 Bean 的通道组；用完即关（关 client 不关组，
     * 与 ProviderConnection 同一口径）。
     */
    private ProbeOutcome call(String baseUrl, String adminKey, String path, long timeoutSeconds) {
        HttpClient client = new HttpClient(baseUrl);
        client.options().group(channelGroup);
        client.options().connectTimeout(CONNECT_TIMEOUT_MS);
        client.options().idleTimeout((int) TimeUnit.SECONDS.toMillis(timeoutSeconds));
        try {
            String session = login(client, adminKey, timeoutSeconds);
            if (session == null) {
                return new ProbeOutcome(false, null,
                        "远端登录失败（管理密钥不正确或管理面未启用）");
            }
            HttpResponse response = client.get(path)
                    .header(header -> header.set("Cookie", "FEAT_SESSION=" + session))
                    .submit()
                    .get(timeoutSeconds, TimeUnit.SECONDS);
            int code = response.statusCode();
            String body = response.body();
            if (code == 200) {
                return new ProbeOutcome(true, body, null);
            }
            // 被纳管网关的 HttpException 渲染 HTML 错误页
            String hint = code == 401 ? "（401：会话未生效——登录成功但 Cookie 未被远端接受）" : "";
            return new ProbeOutcome(false, null, "HTTP " + code + hint + ": " + truncate(body));
        } catch (TimeoutException e) {
            return new ProbeOutcome(false, null, "超时（" + timeoutSeconds + "s）: " + baseUrl);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ProbeOutcome(false, null, "探测被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return new ProbeOutcome(false, null, "连接失败: " + cause.getMessage());
        } catch (Throwable e) {
            return new ProbeOutcome(false, null, "探测异常: " + e.getMessage());
        } finally {
            try {
                client.close();
            } catch (Throwable ignored) {
                // 关闭失败不影响结果上报
            }
        }
    }

    /**
     * 远程登录换会话：{@code POST /login}（body {@code {"key": <admin-key>}}），
     * 从响应 {@code Set-Cookie} 里取 {@code FEAT_SESSION} 值。失败（非 200 / 无 Cookie /
     * 超时）返回 null——调用方按"探测失败"上报，不区分密钥错误与不可达细节。
     */
    private String login(HttpClient client, String adminKey, long timeoutSeconds) {
        if (adminKey == null || adminKey.isEmpty()) {
            return null;
        }
        try {
            JSONObject payload = new JSONObject();
            payload.put("key", adminKey);
            final byte[] bytes = payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            HttpResponse response = client.rest("POST", "/login")
                    .header(header -> header.set("Content-Type", "application/json"))
                    .body(requestBody -> requestBody.write(bytes))
                    .submit()
                    .get(timeoutSeconds, TimeUnit.SECONDS);
            if (response.statusCode() != 200) {
                return null;
            }
            java.util.Collection<String> setCookies = response.getHeaders("Set-Cookie");
            if (setCookies != null) {
                for (String cookie : setCookies) {
                    if (cookie != null && cookie.startsWith("FEAT_SESSION=")) {
                        String value = cookie.substring("FEAT_SESSION=".length());
                        int semi = value.indexOf(';');
                        return semi >= 0 ? value.substring(0, semi) : value;
                    }
                }
            }
            return null;
        } catch (Throwable e) {
            return null;
        }
    }

    private void persistProbe(GatewayInstanceDO instance) {
        if (gatewayInstanceMapper == null) {
            return;
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            session.getMapper(GatewayInstanceMapper.class).updateProbe(instance);
        }
    }

    private static String truncate(String text) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").trim();
        return compact.length() <= 200 ? compact : compact.substring(0, 200) + "…";
    }

    // ------------------------------------------------------------------ 注入（feat-cloud 装配与测试共用）

    public void setGatewayInstanceMapper(GatewayInstanceMapper gatewayInstanceMapper) {
        this.gatewayInstanceMapper = gatewayInstanceMapper;
    }

    public void setSessionFactory(SqlSessionFactory sessionFactory) {
        this.sessionFactory = sessionFactory;
    }
}

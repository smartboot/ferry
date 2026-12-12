/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.instance;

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
import tech.smartboot.ferry.persistence.config.Crypto;
import tech.smartboot.ferry.persistence.entity.GatewayInstance;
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
 * 网关实例纳管的探测服务：管理台主动调各实例的 OpenAPI。
 * <ul>
 *   <li>{@code GET {base-url}/admin/status}——探活 + 拉取运行状态（ready/uptime/入口数…）</li>
 *   <li>{@code POST {base-url}/admin/reload}——远程触发配置热更新</li>
 * </ul>
 * 鉴权头 {@code Authorization: Bearer <admin-key>}（与被纳管网关自身的管理面密钥同一把）。
 * <p>
 * 做成独立 {@code @Bean} 的原因与 {@code DbConfigReloader} 相同：后台轮询需要生命周期
 * （{@code @PostConstruct} 起调度线程、{@code @PreDestroy} 收尾），而 Controller 实例
 * 不进 Bean 容器。order=140：晚于 DbConfigReloader(130)，装配时 Mapper 已就位。
 * <p>
 * 定时任务：Feat 无内置调度器（官方文档口径），用 JDK {@link ScheduledExecutorService}
 * 每 30s 全量轮询一遍全部登记实例；管理台页面另可逐实例手动探测（同步等待，管理面
 * 低频操作可接受）。轮询线程与 IO 线程组都归本 Bean 所有，关闭时一并释放。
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
    /** 远程 reload 的等待上限（远端要重建连接池/路由表，比探活宽） */
    private static final long RELOAD_TIMEOUT_SECONDS = 30;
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
            for (GatewayInstance instance : gatewayInstanceMapper.selectAll()) {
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
     * 同步阻塞至多 {@value #PROBE_TIMEOUT_SECONDS}s（管理台手动探测等待结果是合理语义）。
     */
    public void probe(GatewayInstance instance) {
        String adminKey = Crypto.decrypt(instance.getAdminKeyEncrypted());
        ProbeOutcome outcome = call(instance.getBaseUrl(), adminKey, "GET", "/admin/status", PROBE_TIMEOUT_SECONDS);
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

    /**
     * 远程触发配置热更新：调用 {@code POST /admin/reload}。
     * 返回远端 reload 响应（success/message）；失败抛 RuntimeException（Controller 转 4xx/5xx）。
     * 注意与本地 reload 的语义差异：远端校验失败时它自己的运行时不变。
     */
    public JSONObject remoteReload(GatewayInstance instance) {
        String adminKey = Crypto.decrypt(instance.getAdminKeyEncrypted());
        ProbeOutcome outcome = call(instance.getBaseUrl(), adminKey, "POST", "/admin/reload", RELOAD_TIMEOUT_SECONDS);
        if (!outcome.ok) {
            throw new IllegalStateException("远程 reload 失败: " + outcome.error);
        }
        JSONObject json;
        try {
            json = JSON.parseObject(outcome.body);
        } catch (RuntimeException e) {
            throw new IllegalStateException("远程 reload 响应解析失败: " + truncate(outcome.body));
        }
        if (json == null) {
            json = new JSONObject();
        }
        // reload 是管理动作，顺带刷新一次探测结果（成功/失败都如实记录）
        try {
            probe(instance);
        } catch (RuntimeException ignored) {
            // reload 已成功，探测失败不应让成功结果丢失
        }
        return json;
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
    public String relay(GatewayInstance instance, String method, String path, JSONObject body) {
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
        GatewayInstance instance = gatewayInstanceMapper.selectById(gatewayId);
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

    /**
     * 拼接转发用的查询串：{@code pairs} 为 name/value 成对可变参数，null 或空串的值跳过，
     * 值做 URL 编码（列表过滤参数是用户输入）。{@code base} 不含 gatewayId。
     */
    public static String relayQuery(String base, String... pairs) {
        StringBuilder sb = new StringBuilder(base);
        String sep = "?";
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            String key = pairs[i];
            String value = pairs[i + 1];
            if (value == null || value.isEmpty()) {
                continue;
            }
            sb.append(sep).append(key).append('=').append(urlEncode(value));
            sep = "&";
        }
        return sb.toString();
    }

    /** Java 8 口径的 URL 编码：URLEncoder 是 form 编码，空格变 +，查询串里换回 %20 */
    private static String urlEncode(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            // UTF-8 恒被支持，不可达
            throw new IllegalStateException(e);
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
     * 调用远端网关管理端点。每调用一次临时建一个 {@code HttpClient}（探测 30s 一轮，
     * 没必要为每个实例长驻连接池），共享本 Bean 的通道组；用完即关（关 client 不关组，
     * 与 ProviderConnection 同一口径）。
     */
    private ProbeOutcome call(String baseUrl, String adminKey, String method, String path, long timeoutSeconds) {
        HttpClient client = new HttpClient(baseUrl);
        client.options().group(channelGroup);
        client.options().connectTimeout(CONNECT_TIMEOUT_MS);
        client.options().idleTimeout((int) TimeUnit.SECONDS.toMillis(timeoutSeconds));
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
                        .get(timeoutSeconds, TimeUnit.SECONDS);
            } else {
                response = client.rest(method, path)
                        .header(header -> {
                            if (adminKey != null && !adminKey.isEmpty()) {
                                header.set("Authorization", "Bearer " + adminKey);
                            }
                        })
                        .submit()
                        .get(timeoutSeconds, TimeUnit.SECONDS);
            }
            int code = response.statusCode();
            String body = response.body();
            if (code == 200) {
                return new ProbeOutcome(true, body, null);
            }
            // 被纳管网关的 HttpException 渲染 HTML 错误页；密钥错误时远端 fail-closed 回 404
            String hint = code == 404 ? "（404：远端管理面未启用或管理密钥不正确）" : "";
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

    private void persistProbe(GatewayInstance instance) {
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

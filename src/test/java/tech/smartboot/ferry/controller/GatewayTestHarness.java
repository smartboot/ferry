/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

import tech.smartboot.feat.Feat;
import tech.smartboot.feat.core.server.HttpServer;
import tech.smartboot.feat.core.server.ServerOptions;
import tech.smartboot.feat.router.Router;
import tech.smartboot.ferry.controller.forward.Forwarder;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.metrics.UsageMetrics;
import tech.smartboot.ferry.provider.ProviderRegistry;

/**
 * 集成测试的数据面装配器：手工 new 全部组件并按 Feat Cloud 注解装配的同一语义
 * 组装路由（健康端点的 RouterHandler 精确路由 + 数据面 {@code /*} 通配）。
 * <p>
 * 管理面端点（AdminController）已改为普通值返回方法，其 HTTP 行为（鉴权拦截器、
 * 序列化、reload 状态码）由真实容器的 {@code ContainerBootstrapTest} 覆盖——
 * 普通方法由框架生成代码按请求分发，Router 装配不出来。
 */
public final class GatewayTestHarness {
    public final ProviderRegistry registry;
    public final UsageMetrics metrics;
    public final Forwarder forwarder;
    public final RouterTable routerTable;
    public final GatewayController gatewayController;
    public final HttpServer server;

    private GatewayTestHarness(ProviderRegistry registry, UsageMetrics metrics, Forwarder forwarder,
                               RouterTable routerTable, GatewayController gatewayController, HttpServer server) {
        this.registry = registry;
        this.metrics = metrics;
        this.forwarder = forwarder;
        this.routerTable = routerTable;
        this.gatewayController = gatewayController;
        this.server = server;
    }

    public static GatewayTestHarness start(FerryConfig config, int port) {
        ProviderRegistry registry = new ProviderRegistry();
        registry.setConfig(config);
        registry.init();

        UsageMetrics metrics = new UsageMetrics();
        Forwarder forwarder = new Forwarder();
        forwarder.setProviderRegistry(registry);
        forwarder.setUsageMetrics(metrics);

        RouterTable routerTable = new RouterTable();
        routerTable.setConfig(config);
        routerTable.setForwarder(forwarder);
        routerTable.setUsageMetrics(metrics);
        routerTable.init();

        GatewayController gatewayController = new GatewayController();
        gatewayController.setRouterTable(routerTable);
        gatewayController.setProviderRegistry(registry);

        Router router = new Router();
        // 镜像生成的 CloudService.router()：@RequestMapping 方法的返回值注册为精确路由
        router.route("/healthz", gatewayController.healthz());
        router.route("/readyz", gatewayController.readyz());
        // 数据面通配入口（精确路由优先于它——与容器内一致）
        router.route("/*", gatewayController.dataPlane());

        ServerOptions options = new ServerOptions();
        options.host("127.0.0.1").port(port);
        HttpServer server = Feat.httpServer(options).httpHandler(router);
        server.listen();
        return new GatewayTestHarness(registry, metrics, forwarder, routerTable, gatewayController, server);
    }

    public void shutdown() {
        server.shutdown();
        registry.close();
    }
}

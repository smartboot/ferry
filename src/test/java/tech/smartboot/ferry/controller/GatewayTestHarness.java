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
import tech.smartboot.feat.router.RouterHandler;
import tech.smartboot.ferry.controller.admin.AdminController;
import tech.smartboot.ferry.controller.forward.Forwarder;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.metrics.UsageMetrics;
import tech.smartboot.ferry.provider.ProviderRegistry;

/**
 * 集成测试的网关装配器：手工 new 全部组件并按 <b>Feat Cloud 注解装配的同一语义</b>
 * 组装路由——健康与管理面调用 @RequestMapping 方法取 RouterHandler 注册为精确路由，
 * 数据面注册 {@code /*}。这样测试路径与容器启动路径只差"谁调用装配方法"
 * （容器调生成的 CloudService，测试调这里），行为覆盖等价。
 */
public final class GatewayTestHarness {
    public final ProviderRegistry registry;
    public final UsageMetrics metrics;
    public final Forwarder forwarder;
    public final RouterTable routerTable;
    public final GatewayController gatewayController;
    public final AdminController adminController;
    public final HttpServer server;

    private GatewayTestHarness(ProviderRegistry registry, UsageMetrics metrics, Forwarder forwarder,
                               RouterTable routerTable, GatewayController gatewayController,
                               AdminController adminController, HttpServer server) {
        this.registry = registry;
        this.metrics = metrics;
        this.forwarder = forwarder;
        this.routerTable = routerTable;
        this.gatewayController = gatewayController;
        this.adminController = adminController;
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

        AdminController adminController = new AdminController();
        adminController.setUsageMetrics(metrics);
        adminController.setProviderRegistry(registry);
        adminController.setRouterTable(routerTable);

        Router router = new Router();
        // 镜像生成的 CloudService.router()：@RequestMapping 方法的返回值注册为精确路由
        router.route("/healthz", gatewayController.healthz());
        router.route("/readyz", gatewayController.readyz());
        router.route("/admin/usage", adminController.usage());
        router.route("/admin/metrics", adminController.metrics());
        router.route("/admin/status", adminController.status());
        router.route("/admin/config", adminController.configView());
        router.route("/admin/reload", adminController.reload());
        router.route("/admin/console", adminController.console());
        // 数据面通配入口（精确路由优先于它——与容器内一致）
        RouterHandler dataPlane = gatewayController.dataPlane();
        router.route("/*", dataPlane);

        ServerOptions options = new ServerOptions();
        options.host("127.0.0.1").port(port);
        HttpServer server = Feat.httpServer(options).httpHandler(router);
        server.listen();
        return new GatewayTestHarness(registry, metrics, forwarder, routerTable,
                gatewayController, adminController, server);
    }

    public void shutdown() {
        server.shutdown();
        registry.close();
    }
}

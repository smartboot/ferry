/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry;

import tech.smartboot.feat.cloud.FeatCloud;
import tech.smartboot.feat.core.server.HttpServer;

/**
 * 启动入口。M1 只有一条主链路：<b>数据面转发 + 模型路由</b>。
 * <p>
 * 鉴权 / 配额 / 缓存 / 内容安全 / 审计 / 管理面全部留空，等主链路跑通再接。
 * 配置装载已下沉到数据面（{@code FerryConfigFactory} 的方法级 Bean，路径见 feat.yaml
 * 的 {@code ferry.config}），main 只负责进程级生命周期：起服务、退码语义（配置错误
 * exit 2）、优雅关停。装配分三块，别混在一起：
 * <ul>
 *   <li>{@code server.*}：路由与控制器（Feat Cloud 负责进程、路由、Bean）；</li>
 *   <li>{@code core.*}：配置快照与选路决策，纯内存、可裸测；</li>
 *   <li>{@code provider.*}：上游连接与转发。</li>
 * </ul>
 */
public final class Ferry {
    public static void main(String[] args) {
        HttpServer server = FeatCloud.cloudServer(opt -> opt.setPackages("tech.smartboot.ferry"));
        server.listen();
    }
}

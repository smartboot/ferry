/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 配置快照的持有者。
 * <p>
 * 读路径只有一个 {@link #current()}，拿到的是不可变对象，天然线程安全；
 * 写路径是整体替换。M1 只有启动时加载一次，热加载在 [ADR-0001] 落地时接到 {@link #apply} 上即可，
 * 调用方一行都不用改。
 */
public final class ConfigStore {
    private final AtomicReference<FerryConfig> ref;

    public ConfigStore(FerryConfig config) {
        this.ref = new AtomicReference<FerryConfig>(config);
    }

    public FerryConfig current() {
        return ref.get();
    }

    public void apply(FerryConfig config) {
        ref.set(config);
    }
}

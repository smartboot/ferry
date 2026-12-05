/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 管理面配置。{@code admin.api-keys} 为空时全部管理端点关闭（fail-closed：
 * 没配钥匙就没有管理面，不存在"忘了配钥匙结果裸奔"的状态）。
 */
public final class AdminConfig {
    /**
     * 管理端点访问密钥。空列表 = 管理面整体关闭。
     */
    private final List<String> apiKeys;
    private final boolean enabled;

    public AdminConfig(List<String> apiKeys) {
        this.apiKeys = Collections.unmodifiableList(new ArrayList<String>(apiKeys));
        this.enabled = !apiKeys.isEmpty();
    }

    public List<String> apiKeys() {
        return apiKeys;
    }

    public boolean enabled() {
        return enabled;
    }
}

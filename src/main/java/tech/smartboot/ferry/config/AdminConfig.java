/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 管理面配置。{@code admin.api-keys} 是服务令牌（脚本/网关纳管调用的 Bearer 凭证），
 * 为空时服务令牌通道关闭（fail-closed：没配令牌就不接受 Bearer 调用）；
 * 浏览器登录走数据库 {@code admin_users} 管理员账户，不依赖本配置。
 */
public final class AdminConfig {
    /**
     * 管理面服务令牌（{@code Authorization: Bearer <token>}）。空列表 = 服务令牌通道关闭。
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

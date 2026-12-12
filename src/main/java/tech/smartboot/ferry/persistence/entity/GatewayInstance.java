/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.persistence.entity;

import java.time.OffsetDateTime;

/**
 * gateway_instances 表实体：实例纳管登记项。
 * <p>
 * 一个网关实例 = 一个远端 Ferry 进程的 OpenAPI 接入点（base-url + 管理密钥）。
 * 管理台通过它的 {@code /admin/status}（探活）与 {@code /admin/reload}（远程热更新）
 * 管理它——被纳管方无需任何上报逻辑。
 * <p>
 * admin_key 加密存储（AES-256-GCM），接口层永不回显。
 * 探测结果字段（last_probe_*、remote_status）由探测服务写入，CRUD 不触碰。
 */
public final class GatewayInstance {
    private Long id;
    private String name;
    private String baseUrl;
    private String adminKeyEncrypted;
    private String environment;
    private String description;
    private String status;            // active | disabled
    private OffsetDateTime lastProbeAt;
    private Boolean lastProbeOk;
    private String lastProbeError;
    private String remoteStatus;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;

    public GatewayInstance() {
    }

    public GatewayInstance(String name, String baseUrl, String adminKeyEncrypted,
                           String environment, String description) {
        this.name = name;
        this.baseUrl = baseUrl;
        this.adminKeyEncrypted = adminKeyEncrypted;
        this.environment = environment;
        this.description = description;
        this.status = "active";
    }

    // ------------------------------------------------------------------ getters / setters

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

    public String getAdminKeyEncrypted() { return adminKeyEncrypted; }
    public void setAdminKeyEncrypted(String adminKeyEncrypted) { this.adminKeyEncrypted = adminKeyEncrypted; }

    public String getEnvironment() { return environment; }
    public void setEnvironment(String environment) { this.environment = environment; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public OffsetDateTime getLastProbeAt() { return lastProbeAt; }
    public void setLastProbeAt(OffsetDateTime lastProbeAt) { this.lastProbeAt = lastProbeAt; }

    public Boolean getLastProbeOk() { return lastProbeOk; }
    public void setLastProbeOk(Boolean lastProbeOk) { this.lastProbeOk = lastProbeOk; }

    public String getLastProbeError() { return lastProbeError; }
    public void setLastProbeError(String lastProbeError) { this.lastProbeError = lastProbeError; }

    public String getRemoteStatus() { return remoteStatus; }
    public void setRemoteStatus(String remoteStatus) { this.remoteStatus = remoteStatus; }

    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }

    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
}

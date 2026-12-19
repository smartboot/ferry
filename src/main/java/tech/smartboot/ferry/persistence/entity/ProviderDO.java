/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.persistence.entity;

import java.time.OffsetDateTime;

/**
 * providers 表实体。替代 feat.yaml ferry 段的 services[]。
 * <p>
 * api_key 字段数据库中加密存储（AES-256-GCM），接口层永不回显。
 */
public final class ProviderDO {
    private Long id;
    private String name;
    private String protocol;           // openai | anthropic
    private String baseUrl;
    private String apiKeyEncrypted;    // 加密后的密钥
    private Integer timeoutMs;
    private Integer maxConcurrency;    // NULL = 不限制
    private String status;             // active | disabled
    private String description;
    /** 品牌归属（对标阿里云"关联供应商"）：纯管理元数据，数据面不使用 */
    private String vendor;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;

    public ProviderDO() {
    }

    public ProviderDO(String name, String protocol, String baseUrl, String apiKeyEncrypted,
                    Integer timeoutMs, Integer maxConcurrency) {
        this.name = name;
        this.protocol = protocol;
        this.baseUrl = baseUrl;
        this.apiKeyEncrypted = apiKeyEncrypted;
        this.timeoutMs = timeoutMs;
        this.maxConcurrency = maxConcurrency;
        this.status = "active";
    }

    // ------------------------------------------------------------------ getters / setters

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getProtocol() { return protocol; }
    public void setProtocol(String protocol) { this.protocol = protocol; }

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

    public String getApiKeyEncrypted() { return apiKeyEncrypted; }
    public void setApiKeyEncrypted(String apiKeyEncrypted) { this.apiKeyEncrypted = apiKeyEncrypted; }

    public Integer getTimeoutMs() { return timeoutMs; }
    public void setTimeoutMs(Integer timeoutMs) { this.timeoutMs = timeoutMs; }

    public Integer getMaxConcurrency() { return maxConcurrency; }
    public void setMaxConcurrency(Integer maxConcurrency) { this.maxConcurrency = maxConcurrency; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getVendor() { return vendor; }
    public void setVendor(String vendor) { this.vendor = vendor; }

    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }

    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
}

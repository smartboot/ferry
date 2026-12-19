package tech.smartboot.ferry.persistence.entity;

import java.time.OffsetDateTime;

/** api_keys 表实体 —— 消费者鉴权 Key */
public final class ApiKeyDO {
    private Long id;
    private String name;
    private String keyHash;
    private String keyPrefix;        // sk-xxxx 前 8 位（展示用）
    private String keyEncrypted;     // 可回显副本（Crypto 加密）；NULL = 历史密钥未留存
    private Long apiId;              // NULL = 全局 Key（阶段一先不支持）
    private String status;           // active | disabled | revoked
    private OffsetDateTime lastUsedAt;
    private Long createdBy;
    private OffsetDateTime createdAt;
    private OffsetDateTime expiresAt;

    // 创建响应专用
    private transient String rawKey; // 仅创建时返回一次

    public ApiKeyDO() {}

    public ApiKeyDO(String name, String keyHash, String keyPrefix, Long apiId) {
        this.name = name;
        this.keyHash = keyHash;
        this.keyPrefix = keyPrefix;
        this.apiId = apiId;
        this.status = "active";
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getKeyHash() { return keyHash; }
    public void setKeyHash(String keyHash) { this.keyHash = keyHash; }

    public String getKeyPrefix() { return keyPrefix; }
    public void setKeyPrefix(String keyPrefix) { this.keyPrefix = keyPrefix; }

    public String getKeyEncrypted() { return keyEncrypted; }
    public void setKeyEncrypted(String keyEncrypted) { this.keyEncrypted = keyEncrypted; }

    public Long getApiId() { return apiId; }
    public void setApiId(Long apiId) { this.apiId = apiId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public OffsetDateTime getLastUsedAt() { return lastUsedAt; }
    public void setLastUsedAt(OffsetDateTime lastUsedAt) { this.lastUsedAt = lastUsedAt; }

    public Long getCreatedBy() { return createdBy; }
    public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }

    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }

    public OffsetDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(OffsetDateTime expiresAt) { this.expiresAt = expiresAt; }

    public String getRawKey() { return rawKey; }
    public void setRawKey(String rawKey) { this.rawKey = rawKey; }
}

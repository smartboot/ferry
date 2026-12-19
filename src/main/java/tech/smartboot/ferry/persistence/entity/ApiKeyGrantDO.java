package tech.smartboot.ferry.persistence.entity;

import java.time.OffsetDateTime;

/**
 * api_key_grants 表实体 —— 消费者授权关系（一把 key ↔ 多个 Model API，N:M）。
 * 授权/解除即时生效：鉴权逐请求查库，不依赖热更新。
 */
public final class ApiKeyGrantDO {
    private Long id;
    private Long apiKeyId;
    private Long apiId;
    private OffsetDateTime createdAt;

    // 查询结果补充（JOIN model_apis / api_keys，前端展示用）
    private String apiName;
    private String basePath;
    private String keyName;

    public ApiKeyGrantDO() {}

    public ApiKeyGrantDO(Long apiKeyId, Long apiId) {
        this.apiKeyId = apiKeyId;
        this.apiId = apiId;
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getApiKeyId() { return apiKeyId; }
    public void setApiKeyId(Long apiKeyId) { this.apiKeyId = apiKeyId; }

    public Long getApiId() { return apiId; }
    public void setApiId(Long apiId) { this.apiId = apiId; }

    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }

    public String getApiName() { return apiName; }
    public void setApiName(String apiName) { this.apiName = apiName; }

    public String getBasePath() { return basePath; }
    public void setBasePath(String basePath) { this.basePath = basePath; }

    public String getKeyName() { return keyName; }
    public void setKeyName(String keyName) { this.keyName = keyName; }
}

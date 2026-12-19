package tech.smartboot.ferry.persistence.entity;

import java.time.OffsetDateTime;

/** fallback_routes 表实体 —— model-api 级的降级链 */
public final class FallbackRouteDO {
    private Long id;
    private Long apiId;
    private Long providerId;
    private Long modelId;            // NULL = 沿用客户端请求的模型名
    private Integer position;
    private OffsetDateTime createdAt;

    // 查询结果补充
    private String providerName;
    private String modelName;

    public FallbackRouteDO() {}

    public FallbackRouteDO(Long apiId, Long providerId, Long modelId, Integer position) {
        this.apiId = apiId;
        this.providerId = providerId;
        this.modelId = modelId;
        this.position = position;
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getApiId() { return apiId; }
    public void setApiId(Long apiId) { this.apiId = apiId; }

    public Long getProviderId() { return providerId; }
    public void setProviderId(Long providerId) { this.providerId = providerId; }

    public Long getModelId() { return modelId; }
    public void setModelId(Long modelId) { this.modelId = modelId; }

    public Integer getPosition() { return position; }
    public void setPosition(Integer position) { this.position = position; }

    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }

    public String getProviderName() { return providerName; }
    public void setProviderName(String providerName) { this.providerName = providerName; }

    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }
}

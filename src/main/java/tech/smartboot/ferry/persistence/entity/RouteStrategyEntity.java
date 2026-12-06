package tech.smartboot.ferry.persistence.entity;

import java.time.OffsetDateTime;

/** route_strategies 表实体 —— 公开模型到上游的变体路由 */
public final class RouteStrategyEntity {
    private Long id;
    private Long apiModelId;
    private Long providerId;
    private Long modelId;            // NULL = 同 public_name
    private Integer weight;
    private Integer position;
    private OffsetDateTime createdAt;

    // 查询结果补充（来自 JOIN）
    private String providerName;
    private String modelName;

    public RouteStrategyEntity() {}

    public RouteStrategyEntity(Long apiModelId, Long providerId, Long modelId, Integer weight, Integer position) {
        this.apiModelId = apiModelId;
        this.providerId = providerId;
        this.modelId = modelId;
        this.weight = weight;
        this.position = position;
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getApiModelId() { return apiModelId; }
    public void setApiModelId(Long apiModelId) { this.apiModelId = apiModelId; }

    public Long getProviderId() { return providerId; }
    public void setProviderId(Long providerId) { this.providerId = providerId; }

    public Long getModelId() { return modelId; }
    public void setModelId(Long modelId) { this.modelId = modelId; }

    public Integer getWeight() { return weight; }
    public void setWeight(Integer weight) { this.weight = weight; }

    public Integer getPosition() { return position; }
    public void setPosition(Integer position) { this.position = position; }

    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }

    public String getProviderName() { return providerName; }
    public void setProviderName(String providerName) { this.providerName = providerName; }

    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }
}

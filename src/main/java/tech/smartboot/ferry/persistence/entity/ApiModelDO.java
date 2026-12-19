package tech.smartboot.ferry.persistence.entity;

import java.time.OffsetDateTime;

/** api_models 表实体 —— model-apis 下的公开模型 */
public final class ApiModelDO {
    private Long id;
    private Long apiId;
    private String publicName;
    private String description;
    private String status;
    private Integer position;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;

    public ApiModelDO() {}

    public ApiModelDO(Long apiId, String publicName, Integer position) {
        this.apiId = apiId;
        this.publicName = publicName;
        this.position = position;
        this.status = "active";
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getApiId() { return apiId; }
    public void setApiId(Long apiId) { this.apiId = apiId; }

    public String getPublicName() { return publicName; }
    public void setPublicName(String publicName) { this.publicName = publicName; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public Integer getPosition() { return position; }
    public void setPosition(Integer position) { this.position = position; }

    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }

    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
}

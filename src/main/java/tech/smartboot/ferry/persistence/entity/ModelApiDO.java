package tech.smartboot.ferry.persistence.entity;

import java.time.OffsetDateTime;

/** model_apis 表实体 —— 客户端 API 入口（base-path + 协议 + 鉴权） */
public final class ModelApiDO {
    private Long id;
    private String name;
    private String protocol;       // openai | anthropic
    private String basePath;
    private Boolean authEnabled;
    private String description;
    private String status;         // active | disabled
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;

    public ModelApiDO() {}

    public ModelApiDO(String name, String protocol, String basePath, Boolean authEnabled) {
        this.name = name;
        this.protocol = protocol;
        this.basePath = basePath;
        this.authEnabled = authEnabled;
        this.status = "active";
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getProtocol() { return protocol; }
    public void setProtocol(String protocol) { this.protocol = protocol; }

    public String getBasePath() { return basePath; }
    public void setBasePath(String basePath) { this.basePath = basePath; }

    public Boolean getAuthEnabled() { return authEnabled; }
    public void setAuthEnabled(Boolean authEnabled) { this.authEnabled = authEnabled; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }

    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
}

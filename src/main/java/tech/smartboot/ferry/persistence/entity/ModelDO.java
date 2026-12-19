package tech.smartboot.ferry.persistence.entity;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/** models 表实体 */
public final class ModelDO {
    private Long id;
    private Long providerId;
    private String name;
    private String displayName;
    private String modelType;
    private Integer contextLength;
    /** 每百万 prompt tokens 单价；null = 未定价（成本估算跳过） */
    private BigDecimal inputPrice;
    /** 每百万 completion tokens 单价；null = 未定价 */
    private BigDecimal outputPrice;
    /** 币种口径（CNY/USD 等展示分组用，不参与换算） */
    private String currency;
    private String status;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;

    public ModelDO() {}

    public ModelDO(Long providerId, String name, String displayName, String modelType, Integer contextLength) {
        this.providerId = providerId;
        this.name = name;
        this.displayName = displayName;
        this.modelType = modelType;
        this.contextLength = contextLength;
        this.status = "active";
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getProviderId() { return providerId; }
    public void setProviderId(Long providerId) { this.providerId = providerId; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getDisplayName() { return displayName; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }

    public String getModelType() { return modelType; }
    public void setModelType(String modelType) { this.modelType = modelType; }

    public BigDecimal getInputPrice() { return inputPrice; }
    public void setInputPrice(BigDecimal inputPrice) { this.inputPrice = inputPrice; }

    public BigDecimal getOutputPrice() { return outputPrice; }
    public void setOutputPrice(BigDecimal outputPrice) { this.outputPrice = outputPrice; }

    public String getCurrency() { return currency; }
    public void setCurrency(String currency) { this.currency = currency; }

    public Integer getContextLength() { return contextLength; }
    public void setContextLength(Integer contextLength) { this.contextLength = contextLength; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }

    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
}

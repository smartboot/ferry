package tech.smartboot.ferry.persistence.entity;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/** model_prices 表实体 —— 模型单价的生效区间版本 */
public final class ModelPriceDO {
    private Long id;
    private Long modelId;
    /** 每百万 prompt tokens（非缓存部分）单价；null = 未定价（整行退出估算） */
    private BigDecimal inputPrice;
    /** 每百万 completion tokens 单价 */
    private BigDecimal outputPrice;
    /** 每百万缓存写入 tokens 单价（Anthropic cache creation）；null = 按输入单价估算 */
    private BigDecimal cacheWritePrice;
    /** 每百万缓存读取 tokens 单价（OpenAI cached / Anthropic cache read）；null = 按输入单价估算 */
    private BigDecimal cacheReadPrice;
    private String currency;
    /** 生效起点（含）；记账按请求发生时刻落在的区间取价 */
    private OffsetDateTime effectiveFrom;
    /** 生效终点（不含）；null = 开放区间（直到被新起点顶替） */
    private OffsetDateTime effectiveTo;
    private OffsetDateTime createdAt;

    public ModelPriceDO() {}

    public ModelPriceDO(Long modelId, BigDecimal inputPrice, BigDecimal outputPrice,
                      BigDecimal cacheWritePrice, BigDecimal cacheReadPrice, String currency,
                      OffsetDateTime effectiveFrom, OffsetDateTime effectiveTo) {
        this.modelId = modelId;
        this.inputPrice = inputPrice;
        this.outputPrice = outputPrice;
        this.cacheWritePrice = cacheWritePrice;
        this.cacheReadPrice = cacheReadPrice;
        this.currency = currency;
        this.effectiveFrom = effectiveFrom;
        this.effectiveTo = effectiveTo;
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public Long getModelId() { return modelId; }
    public void setModelId(Long modelId) { this.modelId = modelId; }

    public BigDecimal getInputPrice() { return inputPrice; }
    public void setInputPrice(BigDecimal inputPrice) { this.inputPrice = inputPrice; }

    public BigDecimal getOutputPrice() { return outputPrice; }
    public void setOutputPrice(BigDecimal outputPrice) { this.outputPrice = outputPrice; }

    public BigDecimal getCacheWritePrice() { return cacheWritePrice; }
    public void setCacheWritePrice(BigDecimal cacheWritePrice) { this.cacheWritePrice = cacheWritePrice; }

    public BigDecimal getCacheReadPrice() { return cacheReadPrice; }
    public void setCacheReadPrice(BigDecimal cacheReadPrice) { this.cacheReadPrice = cacheReadPrice; }

    public String getCurrency() { return currency; }
    public void setCurrency(String currency) { this.currency = currency; }

    public OffsetDateTime getEffectiveFrom() { return effectiveFrom; }
    public void setEffectiveFrom(OffsetDateTime effectiveFrom) { this.effectiveFrom = effectiveFrom; }

    public OffsetDateTime getEffectiveTo() { return effectiveTo; }
    public void setEffectiveTo(OffsetDateTime effectiveTo) { this.effectiveTo = effectiveTo; }

    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }
}

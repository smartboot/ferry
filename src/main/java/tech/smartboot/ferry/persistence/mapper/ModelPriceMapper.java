package tech.smartboot.ferry.persistence.mapper;

import org.apache.ibatis.annotations.*;
import tech.smartboot.ferry.persistence.entity.ModelPriceDO;

import java.util.List;

@Mapper
public interface ModelPriceMapper {

    String COLS = "id, model_id, input_price, output_price, cache_write_price, cache_read_price, "
            + "currency, effective_from, effective_to, created_at";

    @Insert("INSERT INTO model_prices (model_id, input_price, output_price, cache_write_price, "
            + "cache_read_price, currency, effective_from, effective_to) "
            + "VALUES (#{modelId}, #{inputPrice}, #{outputPrice}, #{cacheWritePrice}, "
            + "#{cacheReadPrice}, #{currency}, #{effectiveFrom}, #{effectiveTo})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(ModelPriceDO price);

    @Select("SELECT " + COLS + " FROM model_prices WHERE id = #{id}")
    ModelPriceDO selectById(@Param("id") Long id);

    @Select("SELECT " + COLS + " FROM model_prices WHERE model_id = #{modelId} "
            + "ORDER BY effective_from DESC")
    List<ModelPriceDO> selectByModel(@Param("modelId") Long modelId);

    @Select("SELECT " + COLS + " FROM model_prices ORDER BY model_id, effective_from")
    List<ModelPriceDO> selectAll();

    @Update("UPDATE model_prices SET input_price = #{inputPrice}, output_price = #{outputPrice}, "
            + "cache_write_price = #{cacheWritePrice}, cache_read_price = #{cacheReadPrice}, "
            + "currency = #{currency}, effective_from = #{effectiveFrom}, effective_to = #{effectiveTo} "
            + "WHERE id = #{id}")
    int update(ModelPriceDO price);

    @Delete("DELETE FROM model_prices WHERE id = #{id}")
    int deleteById(@Param("id") Long id);

    @Select("SELECT COUNT(*) FROM model_prices WHERE model_id = #{modelId}")
    int countByModel(@Param("modelId") Long modelId);
}

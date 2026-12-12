package tech.smartboot.ferry.api;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.cloud.annotation.Param;
import tech.smartboot.feat.cloud.annotation.PathParam;
import tech.smartboot.feat.cloud.annotation.interceptor.Interceptors;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;

import tech.smartboot.ferry.controller.DbConfigReloader;
import tech.smartboot.ferry.controller.admin.AdminAuthInterceptor;
import tech.smartboot.ferry.controller.admin.AdminSecured;
import tech.smartboot.ferry.instance.GatewayProber;
import tech.smartboot.ferry.persistence.entity.Model;
import tech.smartboot.ferry.persistence.entity.ModelPrice;
import tech.smartboot.ferry.persistence.entity.Provider;
import tech.smartboot.ferry.persistence.mapper.ModelMapper;
import tech.smartboot.ferry.persistence.mapper.ModelPriceMapper;
import tech.smartboot.ferry.persistence.mapper.ProviderMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * 模型与单价区间 CRUD API（DB 模式专属端点）。
 * <p>
 * 路由前缀：{@code /api/v1/models} 与 {@code /api/v1/model-prices}。
 * <p>
 * 网关作用域：请求带 {@code gatewayId} 即转发到被纳管网关的同名 API（GET/DELETE 从
 * 查询串绑定，POST/PUT 从 JSON body 绑定），null 走本地。
 */
@Controller("api/v1")
@Interceptors(AdminAuthInterceptor.class)
public class ModelController implements AdminSecured {

    @Autowired
    private ModelMapper modelMapper;

    @Autowired
    private ModelPriceMapper modelPriceMapper;

    @Autowired
    private ProviderMapper providerMapper;

    /** 模型变更影响路由变体的上游模型名映射，落库后热更新运行时快照 */
    @Autowired
    private DbConfigReloader dbConfigReloader;

    /** 网关作用域转发（gatewayId != null 时资源操作发给被纳管实例） */
    @Autowired
    private GatewayProber gatewayProber;

    /**
     * {@code GET /api/v1/models?providerId=&status=&gatewayId=}：模型列表。
     */
    @RequestMapping(value = "/models", method = RequestMethod.GET)
    public JSONObject list(@Param("providerId") Long providerId,
                           @Param("status") String status,
                           @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "GET",
                    GatewayProber.relayQuery("/api/v1/models", "providerId", str(providerId), "status", status), null);
        }
        if (modelMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式，模型管理需要数据库模式");
        }

        List<Model> models;
        if (providerId != null) {
            models = modelMapper.selectByProvider(providerId);
        } else {
            models = modelMapper.selectAll();
        }

        if (status != null && !status.trim().isEmpty()) {
            List<Model> filtered = new ArrayList<Model>();
            for (Model m : models) {
                if (status.trim().equalsIgnoreCase(m.getStatus())) {
                    filtered.add(m);
                }
            }
            models = filtered;
        }

        JSONObject response = new JSONObject();
        response.put("total", models.size());

        JSONArray items = new JSONArray();
        for (Model m : models) {
            items.add(toJson(m));
        }
        response.put("items", items);
        return response;
    }

    /**
     * {@code GET /api/v1/models/{id}}：模型详情。
     */
    @RequestMapping(value = "/models/{id}", method = RequestMethod.GET)
    public JSONObject detail(@PathParam("id") Long id, @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "GET", "/api/v1/models/" + id, null);
        }
        if (modelMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        Model m = modelMapper.selectById(id);
        if (m == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "模型不存在: " + id);
        }
        return toJson(m);
    }

    /**
     * {@code POST /api/v1/models}：创建模型。
     */
    @RequestMapping(value = "/models", method = RequestMethod.POST)
    public JSONObject create(JSONObject body) {
        Long gatewayId = body.getLong("gatewayId");
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "POST", "/api/v1/models", body);
        }
        if (modelMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }

        List<String> errors = new ArrayList<String>();
        Long providerId = body.getLong("providerId");
        String name = body.getString("name");
        if (providerId == null) {
            errors.add("providerId: 所属供应商不能为空");
        } else if (providerMapper.selectById(providerId) == null) {
            errors.add("providerId: 供应商不存在: " + providerId);
        }
        if (name == null || name.trim().isEmpty()) {
            errors.add("name: 模型名称不能为空");
        }
        if (!errors.isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, String.join("; ", errors));
        }

        Model model = new Model(providerId, name.trim(),
                body.getString("displayName"), body.getString("modelType"),
                body.getInteger("contextLength"));
        modelMapper.insert(model);
        triggerReload();

        JSONObject response = toJson(model);
        response.put("message", "模型创建成功");
        return response;
    }

    /**
     * {@code PUT /api/v1/models/{id}}：更新模型。
     */
    @RequestMapping(value = "/models/{id}", method = RequestMethod.PUT)
    public JSONObject update(@PathParam("id") Long id, JSONObject body) {
        Long gatewayId = body.getLong("gatewayId");
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "PUT", "/api/v1/models/" + id, body);
        }
        if (modelMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        Model existing = modelMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "模型不存在: " + id);
        }

        if (body.getString("displayName") != null) existing.setDisplayName(body.getString("displayName"));
        if (body.getString("modelType") != null) existing.setModelType(body.getString("modelType"));
        if (body.getInteger("contextLength") != null) existing.setContextLength(body.getInteger("contextLength"));
        if (body.getString("status") != null) existing.setStatus(body.getString("status"));

        modelMapper.update(existing);
        triggerReload();

        JSONObject response = toJson(existing);
        response.put("message", "模型更新成功");
        return response;
    }

    /**
     * {@code DELETE /api/v1/models/{id}}：删除模型（有路由引用时拒绝）。
     */
    @RequestMapping(value = "/models/{id}", method = RequestMethod.DELETE)
    public JSONObject delete(@PathParam("id") Long id, @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "DELETE", "/api/v1/models/" + id, null);
        }
        if (modelMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        Model existing = modelMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "模型不存在: " + id);
        }
        int refs = modelMapper.countReferences(id);
        if (refs > 0) {
            throw new HttpException(HttpStatus.CONFLICT,
                    "模型 " + existing.getName() + " 被 " + refs + " 处路由引用，先解除引用再删除");
        }
        modelMapper.deleteById(id);
        triggerReload();

        JSONObject response = new JSONObject();
        response.put("message", "模型已删除: " + existing.getName());
        return response;
    }


    // ------------------------------------------------------------------ 单价区间（版本化定价）

    /**
     * {@code GET /api/v1/models/{id}/prices}：该模型的单价区间列表（按生效起点倒序，
     * 含历史与未来）。区间语义：from 含、to 不含；to 为 null = 开放（直到新起点顶替）。
     */
    @RequestMapping(value = "/models/{id}/prices", method = RequestMethod.GET)
    public JSONObject listPrices(@PathParam("id") Long id, @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "GET", "/api/v1/models/" + id + "/prices", null);
        }
        if (modelPriceMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        if (modelMapper.selectById(id) == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "模型不存在: " + id);
        }
        List<ModelPrice> prices = modelPriceMapper.selectByModel(id);
        JSONObject response = new JSONObject();
        response.put("total", prices.size());
        JSONArray items = new JSONArray();
        for (ModelPrice price : prices) {
            items.add(priceJson(price));
        }
        response.put("items", items);
        return response;
    }

    /**
     * {@code POST /api/v1/models/{id}/prices}：新增单价区间。
     * <pre>
     * {
     *   "inputPrice": 2, "outputPrice": 8,
     *   "cacheWritePrice": 2.5, "cacheReadPrice": 0.2,   // 可选，null = 按输入单价估算
     *   "currency": "CNY",
     *   "effectiveFrom": "2026-12-12T00:00:00+08:00",   // 必填（ISO-8601 带时区）
     *   "effectiveTo": null                               // 可选，null = 开放区间
     * }
     * </pre>
     * 同一模型区间不可重叠——预录入的未来调价到点自动生效，历史请求仍按当时价格记账。
     */
    @RequestMapping(value = "/models/{id}/prices", method = RequestMethod.POST)
    public JSONObject createPrice(@PathParam("id") Long id, JSONObject body) {
        Long gatewayId = body.getLong("gatewayId");
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "POST", "/api/v1/models/" + id + "/prices", body);
        }
        if (modelPriceMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        if (modelMapper.selectById(id) == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "模型不存在: " + id);
        }
        ModelPrice price = parsePriceBody(id, null, body);
        assertNoOverlap(id, null, price);
        modelPriceMapper.insert(price);
        triggerReload();

        JSONObject response = priceJson(price);
        response.put("message", "单价区间已创建，估算立即生效");
        return response;
    }

    /**
     * {@code PUT /api/v1/model-prices/{priceId}}：修改单价区间（价格与时间都可改）。
     */
    @RequestMapping(value = "/model-prices/{priceId}", method = RequestMethod.PUT)
    public JSONObject updatePrice(@PathParam("priceId") Long priceId, JSONObject body) {
        Long gatewayId = body.getLong("gatewayId");
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "PUT", "/api/v1/model-prices/" + priceId, body);
        }
        if (modelPriceMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        ModelPrice existing = modelPriceMapper.selectById(priceId);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "单价区间不存在: " + priceId);
        }
        ModelPrice price = parsePriceBody(existing.getModelId(), priceId, body);
        assertNoOverlap(existing.getModelId(), priceId, price);
        modelPriceMapper.update(price);
        triggerReload();

        JSONObject response = priceJson(price);
        response.put("message", "单价区间已更新，估算立即生效");
        return response;
    }

    /**
     * {@code DELETE /api/v1/model-prices/{priceId}}：删除单价区间。
     */
    @RequestMapping(value = "/model-prices/{priceId}", method = RequestMethod.DELETE)
    public JSONObject deletePrice(@PathParam("priceId") Long priceId, @Param("gatewayId") Long gatewayId) {
        if (gatewayId != null) {
            return gatewayProber.relayJson(gatewayId, "DELETE", "/api/v1/model-prices/" + priceId, null);
        }
        if (modelPriceMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        ModelPrice existing = modelPriceMapper.selectById(priceId);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "单价区间不存在: " + priceId);
        }
        modelPriceMapper.deleteById(priceId);
        triggerReload();
        JSONObject response = new JSONObject();
        response.put("message", "单价区间已删除");
        return response;
    }

    private static JSONObject priceJson(ModelPrice price) {
        JSONObject json = new JSONObject();
        json.put("id", price.getId());
        json.put("modelId", price.getModelId());
        json.put("inputPrice", price.getInputPrice());
        json.put("outputPrice", price.getOutputPrice());
        json.put("cacheWritePrice", price.getCacheWritePrice());
        json.put("cacheReadPrice", price.getCacheReadPrice());
        json.put("currency", price.getCurrency());
        json.put("effectiveFrom", price.getEffectiveFrom() != null ? price.getEffectiveFrom().toString() : null);
        json.put("effectiveTo", price.getEffectiveTo() != null ? price.getEffectiveTo().toString() : null);
        return json;
    }

    /**
     * body → ModelPrice。价格非负校验；from 必填且早于 to；币种缺省 CNY。
     */
    private static ModelPrice parsePriceBody(Long modelId, Long priceId, JSONObject body) {
        java.math.BigDecimal input = body.getBigDecimal("inputPrice");
        java.math.BigDecimal output = body.getBigDecimal("outputPrice");
        java.math.BigDecimal cacheWrite = body.getBigDecimal("cacheWritePrice");
        java.math.BigDecimal cacheRead = body.getBigDecimal("cacheReadPrice");
        if (negative(input) || negative(output) || negative(cacheWrite) || negative(cacheRead)) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "单价不能为负数（每百万 tokens 口径）");
        }
        String fromText = body.getString("effectiveFrom");
        if (fromText == null || fromText.trim().isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "effectiveFrom: 生效起点必填（ISO-8601 带时区）");
        }
        java.time.OffsetDateTime from;
        try {
            from = java.time.OffsetDateTime.parse(fromText.trim());
        } catch (RuntimeException e) {
            throw new HttpException(HttpStatus.BAD_REQUEST,
                    "effectiveFrom: 不是合法的 ISO-8601 时间（示例 2026-12-12T00:00:00+08:00）");
        }
        java.time.OffsetDateTime to = null;
        String toText = body.getString("effectiveTo");
        if (toText != null && !toText.trim().isEmpty()) {
            try {
                to = java.time.OffsetDateTime.parse(toText.trim());
            } catch (RuntimeException e) {
                throw new HttpException(HttpStatus.BAD_REQUEST, "effectiveTo: 不是合法的 ISO-8601 时间");
            }
            if (!to.isAfter(from)) {
                throw new HttpException(HttpStatus.BAD_REQUEST, "effectiveTo 必须晚于 effectiveFrom");
            }
        }
        String currency = body.getString("currency");
        ModelPrice price = new ModelPrice(modelId, input, output, cacheWrite, cacheRead,
                currency == null || currency.trim().isEmpty() ? "CNY" : currency.trim().toUpperCase(java.util.Locale.ROOT),
                from, to);
        if (priceId != null) {
            price.setId(priceId);
        }
        return price;
    }

    private static boolean negative(java.math.BigDecimal value) {
        return value != null && value.signum() < 0;
    }

    /**
     * 区间重叠校验：与同模型其他区间 [from, to) 不相交（to 为 null 视作 +∞）。
     */
    private void assertNoOverlap(Long modelId, Long excludeId, ModelPrice candidate) {
        for (ModelPrice other : modelPriceMapper.selectByModel(modelId)) {
            if (excludeId != null && excludeId.equals(other.getId())) {
                continue;
            }
            java.time.OffsetDateTime otherStart = other.getEffectiveFrom();
            java.time.OffsetDateTime otherEnd = other.getEffectiveTo();
            boolean candidateStartsBeforeOtherEnd = candidate.getEffectiveFrom()
                    .isBefore(otherEnd == null ? java.time.OffsetDateTime.MAX : otherEnd);
            boolean candidateEndsAfterOtherStart = candidate.getEffectiveTo() == null
                    || candidate.getEffectiveTo().isAfter(otherStart);
            if (candidateStartsBeforeOtherEnd && candidateEndsAfterOtherStart) {
                throw new HttpException(HttpStatus.CONFLICT,
                        "生效区间与已有区间重叠（" + otherStart + " 起）；同一模型的区间必须前后衔接或不相交");
            }
        }
    }

    /** 当前时刻生效的价格区间（无 = null）。 */
    private ModelPrice currentPriceOf(Long modelId) {
        java.time.OffsetDateTime now = java.time.OffsetDateTime.now();
        for (ModelPrice price : modelPriceMapper.selectByModel(modelId)) {
            if (!price.getEffectiveFrom().isAfter(now)
                    && (price.getEffectiveTo() == null || price.getEffectiveTo().isAfter(now))) {
                return price;
            }
        }
        return null;
    }
    private JSONObject toJson(Model m) {
        JSONObject json = new JSONObject();
        json.put("id", m.getId());
        json.put("providerId", m.getProviderId());
        // 补充供应商名称（前端展示用）
        if (providerMapper != null && m.getProviderId() != null) {
            Provider p = providerMapper.selectById(m.getProviderId());
            if (p != null) json.put("providerName", p.getName());
        }
        json.put("name", m.getName());
        json.put("displayName", m.getDisplayName() != null ? m.getDisplayName() : m.getName());
        json.put("modelType", m.getModelType());
        json.put("contextLength", m.getContextLength());
        // 回显"当前时刻"生效区间的价格（全部区间在 /models/{id}/prices 查看）
        if (modelPriceMapper != null) {
            ModelPrice current = currentPriceOf(m.getId());
            if (current != null) {
                json.put("inputPrice", current.getInputPrice());
                json.put("outputPrice", current.getOutputPrice());
                json.put("cacheWritePrice", current.getCacheWritePrice());
                json.put("cacheReadPrice", current.getCacheReadPrice());
                json.put("currency", current.getCurrency());
            }
            json.put("priceVersions", modelPriceMapper.countByModel(m.getId()));
        }
        json.put("status", m.getStatus());
        return json;
    }

    public void setModelMapper(ModelMapper modelMapper) {
        this.modelMapper = modelMapper;
    }

    public void setModelPriceMapper(ModelPriceMapper modelPriceMapper) {
        this.modelPriceMapper = modelPriceMapper;
    }

    public void setProviderMapper(ProviderMapper providerMapper) {
        this.providerMapper = providerMapper;
    }

    public void setDbConfigReloader(DbConfigReloader dbConfigReloader) {
        this.dbConfigReloader = dbConfigReloader;
    }

    public void setGatewayProber(GatewayProber gatewayProber) {
        this.gatewayProber = gatewayProber;
    }

    /** relayQuery 取 String 可变参数：null 的 Long 转成 null 跳过，非 null 转十进制文本 */
    private static String str(Long value) {
        return value == null ? null : value.toString();
    }

    /**
     * 模型变更落库后热更新运行时（路由表重建）。失败语义：数据已保存，
     * 运行时保持旧快照，重启后生效——显式报 500 提示运维。
     */
    private void triggerReload() {
        try {
            dbConfigReloader.reloadFromDb();
        } catch (RuntimeException e) {
            throw new HttpException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "模型已保存，但运行时热更新失败（当前仍是旧配置，重启后生效）: " + e.getMessage());
        }
    }
}

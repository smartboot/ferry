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
import tech.smartboot.feat.router.Context;
import tech.smartboot.ferry.controller.DbConfigReloader;
import tech.smartboot.ferry.controller.admin.AdminAuthInterceptor;
import tech.smartboot.ferry.controller.admin.AdminSecured;
import tech.smartboot.ferry.persistence.entity.Model;
import tech.smartboot.ferry.persistence.entity.Provider;
import tech.smartboot.ferry.persistence.mapper.ModelMapper;
import tech.smartboot.ferry.persistence.mapper.ProviderMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * 模型 CRUD API（DB 模式专属端点）。
 * <p>
 * 路由前缀：{@code /api/v1/models}
 */
@Controller("api/v1")
@Interceptors(AdminAuthInterceptor.class)
public class ModelController implements AdminSecured {

    @Autowired
    private ModelMapper modelMapper;

    @Autowired
    private ProviderMapper providerMapper;

    /** 模型变更影响路由变体的上游模型名映射，落库后热更新运行时快照 */
    @Autowired
    private DbConfigReloader dbConfigReloader;

    /**
     * {@code GET /api/v1/models?providerId=&status=}：模型列表。
     */
    @RequestMapping(value = "/models", method = RequestMethod.GET)
    public JSONObject list(Context ctx, @Param("providerId") Long providerId,
                           @Param("status") String status) {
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
    public JSONObject detail(@PathParam("id") Long id, Context ctx) {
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
    public JSONObject create(Context ctx, JSONObject body) {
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
    public JSONObject update(@PathParam("id") Long id, Context ctx, JSONObject body) {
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
        applyPricing(existing, body);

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
    public JSONObject delete(@PathParam("id") Long id, Context ctx) {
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

    /**
     * 单价字段落库（body 含任一价格键即进入定价分支）：
     * null = 清除定价（该模型退出成本估算）；负数拒绝；币种缺省 CNY。
     * 字段存在性用 containsKey 判断——显式传 null 才是"清除"，不传是"不动"。
     */
    private static void applyPricing(Model existing, JSONObject body) {
        boolean hasPricing = body.containsKey("inputPrice") || body.containsKey("outputPrice")
                || body.containsKey("currency");
        if (!hasPricing) {
            return;
        }
        java.math.BigDecimal input = body.getBigDecimal("inputPrice");
        java.math.BigDecimal output = body.getBigDecimal("outputPrice");
        if ((input != null && input.signum() < 0) || (output != null && output.signum() < 0)) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "单价不能为负数（每百万 tokens 口径）");
        }
        existing.setInputPrice(input);
        existing.setOutputPrice(output);
        String currency = body.getString("currency");
        if (currency != null && !currency.trim().isEmpty()) {
            existing.setCurrency(currency.trim().toUpperCase(java.util.Locale.ROOT));
        } else if (existing.getCurrency() == null || existing.getCurrency().trim().isEmpty()) {
            existing.setCurrency("CNY");
        }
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
        json.put("inputPrice", m.getInputPrice());
        json.put("outputPrice", m.getOutputPrice());
        json.put("currency", m.getCurrency());
        json.put("status", m.getStatus());
        return json;
    }

    public void setModelMapper(ModelMapper modelMapper) {
        this.modelMapper = modelMapper;
    }

    public void setProviderMapper(ProviderMapper providerMapper) {
        this.providerMapper = providerMapper;
    }

    public void setDbConfigReloader(DbConfigReloader dbConfigReloader) {
        this.dbConfigReloader = dbConfigReloader;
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

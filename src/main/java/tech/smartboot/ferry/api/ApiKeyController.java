package tech.smartboot.ferry.api;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.cloud.annotation.Param;
import tech.smartboot.feat.cloud.annotation.PathParam;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.ferry.metrics.KeyHasher;
import tech.smartboot.ferry.persistence.entity.ApiKey;
import tech.smartboot.ferry.persistence.mapper.ApiKeyMapper;
import tech.smartboot.ferry.persistence.mapper.ModelApiMapper;

import java.security.SecureRandom;
import java.util.List;

/**
 * 消费者 API Key 管理 API（DB 模式专属端点）。
 * <p>
 * 路由前缀：{@code /api/v1/api-keys}
 * <p>
 * 密钥安全约定：
 * <ul>
 *   <li>创建时生成 {@code sk_} + 32 字节随机 hex（66 字符）</li>
 *   <li>存储只保留 SHA-256 hash + 展示前缀</li>
 *   <li>完整密钥仅在创建响应中返回一次</li>
 *   <li>列表 / 详情接口永不回显完整密钥</li>
 * </ul>
 */
@Controller("api/v1")
public class ApiKeyController {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    @Autowired
    private ApiKeyMapper apiKeyMapper;

    @Autowired
    private ModelApiMapper modelApiMapper;

    // ------------------------------------------------------------------ GET

    /**
     * {@code GET /api/v1/api-keys?apiId=&status=}：密钥列表（脱敏）。
     */
    @RequestMapping(value = "/api-keys", method = RequestMethod.GET)
    public JSONObject list(@Param("apiId") Long apiId,
                           @Param("status") String status) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式，API Key 管理需要数据库模式");
        }

        List<ApiKey> keys;
        if (apiId != null) {
            keys = apiKeyMapper.selectByApi(apiId);
        } else {
            keys = apiKeyMapper.selectAll();
        }

        if (status != null && !status.trim().isEmpty()) {
            List<ApiKey> filtered = new java.util.ArrayList<ApiKey>();
            for (ApiKey k : keys) {
                if (status.trim().equalsIgnoreCase(k.getStatus())) {
                    filtered.add(k);
                }
            }
            keys = filtered;
        }

        JSONObject response = new JSONObject();
        response.put("total", keys.size());

        JSONArray items = new JSONArray();
        for (ApiKey k : keys) {
            items.add(toJson(k));
        }
        response.put("items", items);
        return response;
    }

    // ------------------------------------------------------------------ POST

    /**
     * {@code POST /api/v1/api-keys}：创建密钥（唯一一次返回完整 key）。
     * <p>
     * 请求体：{"name": "客服前端", "apiId": 1}
     */
    @RequestMapping(value = "/api-keys", method = RequestMethod.POST)
    public JSONObject create(JSONObject body) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }

        String name = body.getString("name");
        Long apiId = body.getLong("apiId");
        if (name == null || name.trim().isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "name: 密钥名称不能为空");
        }
        if (apiId == null) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "apiId: 关联的模型 API 入口不能为空");
        }
        if (modelApiMapper.selectById(apiId) == null) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "apiId: 模型 API 入口不存在: " + apiId);
        }

        // 生成密钥：sk_ + 32 字节随机 hex
        String rawKey = generateKey();
        String keyHash = KeyHasher.sha256Hex(rawKey);
        String keyPrefix = rawKey.substring(0, 8);

        ApiKey key = new ApiKey(name.trim(), keyHash, keyPrefix, apiId);
        key.setExpiresAt(body.getString("expiresAt") != null
                ? java.time.OffsetDateTime.parse(body.getString("expiresAt")) : null);
        apiKeyMapper.insert(key);

        // 返回完整密钥（唯一一次）
        JSONObject response = toJson(key);
        response.put("key", rawKey);
        response.put("message", "密钥创建成功。请立即保存——完整密钥仅此一次显示，之后无法找回。");
        return response;
    }

    // ------------------------------------------------------------------ 状态操作

    /**
     * {@code POST /api/v1/api-keys/{id}/enable}
     */
    @RequestMapping(value = "/api-keys/{id}/enable", method = RequestMethod.POST)
    public JSONObject enable(@PathParam("id") Long id) {
        return updateStatus(id, "active", "已启用");
    }

    /**
     * {@code POST /api/v1/api-keys/{id}/disable}
     */
    @RequestMapping(value = "/api-keys/{id}/disable", method = RequestMethod.POST)
    public JSONObject disable(@PathParam("id") Long id) {
        return updateStatus(id, "disabled", "已禁用");
    }

    /**
     * {@code POST /api/v1/api-keys/{id}/revoke}：吊销（不可恢复）。
     */
    @RequestMapping(value = "/api-keys/{id}/revoke", method = RequestMethod.POST)
    public JSONObject revoke(@PathParam("id") Long id) {
        return updateStatus(id, "revoked", "已吊销（不可恢复）");
    }

    /**
     * {@code DELETE /api/v1/api-keys/{id}}：物理删除。
     */
    @RequestMapping(value = "/api-keys/{id}", method = RequestMethod.DELETE)
    public JSONObject delete(@PathParam("id") Long id) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        ApiKey existing = apiKeyMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "密钥不存在: " + id);
        }
        apiKeyMapper.deleteById(id);

        JSONObject response = new JSONObject();
        response.put("message", "密钥已删除: " + existing.getName());
        return response;
    }

    // ------------------------------------------------------------------ 内部方法

    private JSONObject updateStatus(Long id, String status, String message) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        ApiKey existing = apiKeyMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "密钥不存在: " + id);
        }
        apiKeyMapper.updateStatus(id, status);

        JSONObject response = new JSONObject();
        response.put("message", "密钥 " + existing.getName() + " " + message);
        return response;
    }

    private String generateKey() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder("sk_");
        for (byte b : bytes) {
            sb.append(HEX[(b >> 4) & 0xf]).append(HEX[b & 0xf]);
        }
        return sb.toString();
    }

    private JSONObject toJson(ApiKey k) {
        JSONObject json = new JSONObject();
        json.put("id", k.getId());
        json.put("name", k.getName());
        json.put("keyPrefix", k.getKeyPrefix());
        json.put("apiId", k.getApiId());
        json.put("status", k.getStatus());
        json.put("lastUsedAt", k.getLastUsedAt() != null ? k.getLastUsedAt().toString() : null);
        json.put("createdAt", k.getCreatedAt() != null ? k.getCreatedAt().toString() : null);
        json.put("expiresAt", k.getExpiresAt() != null ? k.getExpiresAt().toString() : null);
        return json;
    }

    public void setApiKeyMapper(ApiKeyMapper apiKeyMapper) {
        this.apiKeyMapper = apiKeyMapper;
    }

    public void setModelApiMapper(ModelApiMapper modelApiMapper) {
        this.modelApiMapper = modelApiMapper;
    }
}

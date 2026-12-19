package tech.smartboot.ferry.controller.api;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import tech.smartboot.feat.cloud.annotation.Autowired;
import tech.smartboot.feat.cloud.annotation.Controller;
import tech.smartboot.feat.cloud.annotation.RequestMapping;
import tech.smartboot.feat.cloud.annotation.RequestMethod;
import tech.smartboot.feat.cloud.annotation.Param;
import tech.smartboot.feat.cloud.annotation.PathParam;
import tech.smartboot.feat.core.common.HttpStatus;
import tech.smartboot.feat.core.common.exception.HttpException;
import tech.smartboot.ferry.security.KeyHasher;
import tech.smartboot.ferry.security.Crypto;
import tech.smartboot.ferry.persistence.entity.ApiKeyDO;
import tech.smartboot.ferry.persistence.entity.ApiKeyGrantDO;
import tech.smartboot.ferry.persistence.mapper.ApiKeyGrantMapper;
import tech.smartboot.ferry.persistence.mapper.ApiKeyMapper;
import tech.smartboot.ferry.persistence.mapper.ModelApiMapper;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 消费者 API Key 管理 API（DB 模式专属端点）。
 * <p>
 * 路由前缀：{@code /api/v1/api-keys}
 * <p>
 * 密钥安全约定：
 * <ul>
 *   <li>创建时生成 {@code sk_} + 32 字节随机 hex（66 字符）</li>
 *   <li>鉴权存储只依赖 SHA-256 hash + 展示前缀（数据面查 {@code key_hash}，与副本无关）</li>
 *   <li>创建时另存一份 {@code Crypto}（AES-256-GCM）加密的可回显副本 {@code key_encrypted}，
 *       与供应商密钥同一套加密口径——供管理台"示例验证"按需解密真实密钥</li>
 *   <li>完整密钥在创建响应中返回一次；之后的获取走 {@code GET /api-keys/{id}/key}
 *       （管理台会话鉴权内，解密副本）</li>
 *   <li>列表 / 详情接口仍不回显完整密钥（列表只给前缀）</li>
 * </ul>
 * <p>
 * 网关作用域：路由级拦截器（{@link tech.smartboot.ferry.controller.api.ApiInterceptor}）
 * 按查询串 {@code gatewayId} 整请求转发到被纳管网关的同名 API；本类只有本地逻辑。
 */
@Controller("api/v1")
public class ApiKeyController {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    @Autowired
    private ApiKeyMapper apiKeyMapper;

    @Autowired
    private ModelApiMapper modelApiMapper;

    @Autowired
    private ApiKeyGrantMapper apiKeyGrantMapper;

    @Autowired
    private SqlSessionFactory sessionFactory;

    // ------------------------------------------------------------------ GET

    /**
     * {@code GET /api/v1/api-keys?apiId=&excludeApiId=&status=&name=&page=&pageSize=}：
     * 密钥分页列表（脱敏）。pageSize 上限 200，默认 20。
     */
    @RequestMapping(value = "/api-keys", method = RequestMethod.GET)
    public JSONObject list(@Param("apiId") Long apiId,
                           @Param("excludeApiId") Long excludeApiId,
                           @Param("status") String status, @Param("name") String name,
                           @Param("page") Integer page, @Param("pageSize") Integer pageSize) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式，API Key 管理需要数据库模式");
        }

        int pageNo = page == null || page < 1 ? 1 : page;
        int size = pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 200);
        String statusFilter = status == null ? null : status.trim();
        String nameFilter = name == null || name.trim().isEmpty() ? null : name.trim();

        long total = apiKeyMapper.countKeys(apiId, excludeApiId, statusFilter, nameFilter);
        List<ApiKeyDO> keys = total == 0
                ? java.util.Collections.<ApiKeyDO>emptyList()
                : apiKeyMapper.selectPage(apiId, excludeApiId, statusFilter, nameFilter,
                        (pageNo - 1) * size, size);

        JSONObject response = new JSONObject();
        response.put("total", total);

        // 授权列批量预取（替代 toJson 逐 key 两次查询的 N+1）：
        // 授权关系一条 IN 批查；主授权名映射 model_apis 小表全量（个位数行）
        Map<Long, List<String>> grantedBykey = selectGrantsBatch(keys);

        JSONArray items = new JSONArray();
        for (ApiKeyDO k : keys) {
            items.add(toJson(k, grantedBykey.get(k.getId())));
        }
        response.put("items", items);
        return response;
    }

    /**
     * 批量预取页内 key 的授权集合：{keyId -> [api 名, ...]}（主授权 ∪ 多选授权，去重）。
     */
    private Map<Long, List<String>> selectGrantsBatch(List<ApiKeyDO> keys) {
        Map<Long, List<String>> result = new java.util.HashMap<Long, List<String>>();
        if (keys.isEmpty()) {
            return result;
        }

        // 主授权名：model_apis 是个位数行的小表，一次取全量做 id -> name
        Map<Long, String> apiNames = new java.util.HashMap<Long, String>();
        for (tech.smartboot.ferry.persistence.entity.ModelApiDO api : modelApiMapper.selectAll()) {
            apiNames.put(api.getId(), api.getName());
        }

        List<Long> keyIds = new ArrayList<Long>(keys.size());
        for (ApiKeyDO k : keys) {
            keyIds.add(k.getId());
            // 主授权先落位（保持原有展示顺序：主授权在前）
            List<String> granted = new ArrayList<String>();
            if (k.getApiId() != null) {
                String primary = apiNames.get(k.getApiId());
                if (primary != null) {
                    granted.add(primary);
                }
            }
            result.put(k.getId(), granted);
        }

        // 多选授权一条 IN 批查（走 api_key_grants(api_key_id) 首列索引）
        for (ApiKeyGrantDO g : apiKeyGrantMapper.selectByApiKeys(keyIds)) {
            List<String> granted = result.get(g.getApiKeyId());
            if (granted != null && g.getApiName() != null && !granted.contains(g.getApiName())) {
                granted.add(g.getApiName());
            }
        }
        return result;
    }

    /**
     * {@code GET /api/v1/api-keys/{id}/key}：回显完整密钥（解密 key_encrypted 副本）。
     * <p>
     * 供管理台"示例验证"用真实消费者密钥生成可运行命令。仅管理台会话可达（AdminInterceptor
     * 守卫）；历史密钥无副本时 key 为 null（哈希不可逆，无法找回），响应附说明。
     */
    @RequestMapping(value = "/api-keys/{id}/key", method = RequestMethod.GET)
    public JSONObject revealKey(@PathParam("id") Long id) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        ApiKeyDO key = apiKeyMapper.selectById(id);
        if (key == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "密钥不存在: " + id);
        }
        JSONObject response = new JSONObject();
        response.put("id", key.getId());
        response.put("name", key.getName());
        response.put("status", key.getStatus());
        if (key.getKeyEncrypted() == null) {
            response.put("key", null);
            response.put("message", "该密钥创建于副本留存机制之前，库里只有哈希，完整密钥无法找回。");
        } else {
            response.put("key", Crypto.decrypt(key.getKeyEncrypted()));
        }
        return response;
    }

    /**
     * {@code GET /api/v1/api-keys/{id}/grants}：某把 key 的授权关系列表。
     */
    @RequestMapping(value = "/api-keys/{id}/grants", method = RequestMethod.GET)
    public JSONObject listGrants(@PathParam("id") Long id) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        if (apiKeyMapper.selectById(id) == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "密钥不存在: " + id);
        }
        List<ApiKeyGrantDO> grants = apiKeyGrantMapper.selectByApiKey(id);
        JSONObject response = new JSONObject();
        response.put("total", grants.size());
        JSONArray items = new JSONArray();
        for (ApiKeyGrantDO g : grants) {
            JSONObject j = new JSONObject();
            j.put("id", g.getId());
            j.put("apiId", g.getApiId());
            j.put("apiName", g.getApiName());
            j.put("basePath", g.getBasePath());
            j.put("createdAt", g.getCreatedAt() != null ? g.getCreatedAt().toString() : null);
            items.add(j);
        }
        response.put("items", items);
        return response;
    }

    // ------------------------------------------------------------------ POST

    /**
     * {@code POST /api/v1/api-keys}：创建密钥（唯一一次返回完整 key）。
     * <p>
     * 请求体：{"name": "客服前端", "apiId": 1} 或多选授权 {"name": "...", "apiIds": [1, 2]}，
     * expiresAt 为 ISO-8601（可选）。apiId 语义上等于单元素 apiIds（向后兼容）。
     */
    @RequestMapping(value = "/api-keys", method = RequestMethod.POST)
    public JSONObject create(JSONObject body) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }

        String name = body.getString("name");
        if (name == null || name.trim().isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "name: 密钥名称不能为空");
        }
        List<Long> apiIds = resolveApiIds(body);
        if (apiIds.isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "apiIds: 至少授权一个 Model API");
        }
        for (Long apiId : apiIds) {
            if (modelApiMapper.selectById(apiId) == null) {
                throw new HttpException(HttpStatus.BAD_REQUEST, "apiIds: 模型 API 入口不存在: " + apiId);
            }
        }

        // 生成密钥：sk_ + 32 字节随机 hex
        String rawKey = generateKey();
        String keyHash = KeyHasher.sha256Hex(rawKey);
        String keyPrefix = rawKey.substring(0, 8);

        ApiKeyDO key = new ApiKeyDO(name.trim(), keyHash, keyPrefix, apiIds.get(0));
        key.setKeyEncrypted(Crypto.encrypt(rawKey));
        key.setExpiresAt(body.getString("expiresAt") != null
                ? java.time.OffsetDateTime.parse(body.getString("expiresAt")) : null);
        apiKeyMapper.insert(key);

        // 授权关系（N:M）：鉴权 = api_keys.api_id 单选 ∪ api_key_grants 多选的并集
        for (Long apiId : apiIds) {
            apiKeyGrantMapper.insert(new ApiKeyGrantDO(key.getId(), apiId));
        }

        // 返回完整密钥（唯一一次）
        JSONObject response = toJson(key);
        response.put("key", rawKey);
        response.put("message", "密钥创建成功。请立即保存——完整密钥仅此一次显示，之后无法找回。");
        return response;
    }

    /**
     * 解析授权入口集合：优先 apiIds 数组，回落到旧 apiId 单选。
     */
    private static List<Long> resolveApiIds(JSONObject body) {
        List<Long> apiIds = new ArrayList<Long>();
        JSONArray idsJson = body.getJSONArray("apiIds");
        if (idsJson != null) {
            for (int i = 0; i < idsJson.size(); i++) {
                Long id = idsJson.getLong(i);
                if (id != null && !apiIds.contains(id)) {
                    apiIds.add(id);
                }
            }
        }
        if (apiIds.isEmpty() && body.getLong("apiId") != null) {
            apiIds.add(body.getLong("apiId"));
        }
        return apiIds;
    }

    /**
     * {@code PUT /api/v1/api-keys/{id}/grants}：整体替换授权关系（对标阿里云"授权面板"的
     * 已选集合语义）。请求体：{"apiIds": [1, 2]}；空数组 = 清空全部授权（api_id 主授权
     * 同步置 NULL，数据面鉴权对空集合 fail-closed）。鉴权逐请求查库，替换即时生效。
     */
    @RequestMapping(value = "/api-keys/{id}/grants", method = RequestMethod.PUT)
    public JSONObject replaceGrants(@PathParam("id") Long id, JSONObject body) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        ApiKeyDO existing = apiKeyMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "密钥不存在: " + id);
        }
        List<Long> apiIds = resolveApiIds(body);
        if (!body.containsKey("apiIds") && !body.containsKey("apiId")) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "apiIds: 请求体缺少授权集合（空数组 = 清空全部授权）");
        }
        for (Long apiId : apiIds) {
            if (modelApiMapper.selectById(apiId) == null) {
                throw new HttpException(HttpStatus.BAD_REQUEST, "apiIds: 模型 API 入口不存在: " + apiId);
            }
        }

        // 事务内整体替换：授权表先删后插，api_id 主授权同步为首个选中项
        // （api_id 与授权表是 UNION 关系，不同步的话主授权永远无法解除）
        try (SqlSession session = sessionFactory.openSession(false)) {
            try {
                ApiKeyGrantMapper grantMapper = session.getMapper(ApiKeyGrantMapper.class);
                grantMapper.deleteByApiKey(id);
                for (Long apiId : apiIds) {
                    grantMapper.insert(new ApiKeyGrantDO(id, apiId));
                }
                ApiKeyMapper keyMapper = session.getMapper(ApiKeyMapper.class);
                keyMapper.updateApiId(id, apiIds.isEmpty() ? null : apiIds.get(0));
                session.commit();
            } catch (Exception e) {
                session.rollback();
                throw e;
            }
        }

        List<ApiKeyGrantDO> grants = apiKeyGrantMapper.selectByApiKey(id);
        JSONObject response = new JSONObject();
        response.put("total", grants.size());
        JSONArray items = new JSONArray();
        for (ApiKeyGrantDO g : grants) {
            items.add(g.getApiId());
        }
        response.put("apiIds", items);
        response.put("message", "授权已更新: " + existing.getName() + " 可访问 " + grants.size() + " 个 Model API（即时生效）");
        return response;
    }

    /**
     * {@code DELETE /api/v1/api-keys/{id}/grants/{apiId}}：解除单条授权（对标阿里云"解除授权"）。
     * 允许解除最后一条（api_id 主授权同步置 NULL，空授权 = 数据面全部拒绝）。
     */
    @RequestMapping(value = "/api-keys/{id}/grants/{apiId}", method = RequestMethod.DELETE)
    public JSONObject revokeGrant(@PathParam("id") Long id, @PathParam("apiId") Long apiId) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        ApiKeyDO existing = apiKeyMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "密钥不存在: " + id);
        }
        // 先同步主授权列（api_id 与授权表是 UNION 关系，被解除的恰好是主授权时必须一起清，
        // 否则授权表删了、主授权还在，解除不生效）
        if (apiId.equals(existing.getApiId())) {
            apiKeyMapper.updateApiId(id, null);
        }
        int removed = apiKeyGrantMapper.deleteOne(id, apiId);
        JSONObject response = new JSONObject();
        response.put("message", removed > 0
                ? "已解除授权（即时生效）: " + existing.getName() + " -> API " + apiId
                : "授权关系不存在: " + existing.getName() + " -> API " + apiId);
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
        ApiKeyDO existing = apiKeyMapper.selectById(id);
        if (existing == null) {
            throw new HttpException(HttpStatus.NOT_FOUND, "密钥不存在: " + id);
        }
        apiKeyMapper.deleteById(id);

        JSONObject response = new JSONObject();
        response.put("message", "密钥已删除: " + existing.getName());
        return response;
    }

    // ------------------------------------------------------------------ 批量操作

    /**
     * {@code POST /api/v1/api-keys/batch-enable}：批量启用。
     */
    @RequestMapping(value = "/api-keys/batch-enable", method = RequestMethod.POST)
    public JSONObject batchEnable(JSONObject body) {
        return batchUpdateStatus(body, "active", "已启用");
    }

    /**
     * {@code POST /api/v1/api-keys/batch-disable}：批量禁用。
     */
    @RequestMapping(value = "/api-keys/batch-disable", method = RequestMethod.POST)
    public JSONObject batchDisable(JSONObject body) {
        return batchUpdateStatus(body, "disabled", "已禁用");
    }

    /**
     * {@code POST /api/v1/api-keys/batch-delete}：批量删除。
     */
    @RequestMapping(value = "/api-keys/batch-delete", method = RequestMethod.POST)
    public JSONObject batchDelete(JSONObject body) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        java.util.List<Long> ids = parseIds(body);
        if (ids.isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "ids: 至少提供一个密钥 ID");
        }
        int deleted = 0;
        for (Long id : ids) {
            ApiKeyDO existing = apiKeyMapper.selectById(id);
            if (existing != null) {
                apiKeyMapper.deleteById(id);
                deleted++;
            }
        }
        JSONObject response = new JSONObject();
        response.put("deleted", deleted);
        response.put("message", "已删除 " + deleted + " 个密钥");
        return response;
    }

    private JSONObject batchUpdateStatus(JSONObject body, String status, String label) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        java.util.List<Long> ids = parseIds(body);
        if (ids.isEmpty()) {
            throw new HttpException(HttpStatus.BAD_REQUEST, "ids: 至少提供一个密钥 ID");
        }
        int updated = 0;
        for (Long id : ids) {
            ApiKeyDO existing = apiKeyMapper.selectById(id);
            if (existing != null) {
                apiKeyMapper.updateStatus(id, status);
                updated++;
            }
        }
        JSONObject response = new JSONObject();
        response.put("updated", updated);
        response.put("message", "已" + label + " " + updated + " 个密钥");
        return response;
    }

    private java.util.List<Long> parseIds(JSONObject body) {
        java.util.List<Long> ids = new java.util.ArrayList<Long>();
        com.alibaba.fastjson2.JSONArray arr = body.getJSONArray("ids");
        if (arr != null) {
            for (int i = 0; i < arr.size(); i++) {
                Long id = arr.getLong(i);
                if (id != null) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    // ------------------------------------------------------------------ 内部方法

    private JSONObject updateStatus(Long id, String status, String message) {
        if (apiKeyMapper == null) {
            throw new HttpException(HttpStatus.CONFLICT, "当前部署为 YAML 模式");
        }
        ApiKeyDO existing = apiKeyMapper.selectById(id);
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

    /** 单实体序列化（创建响应等单条场景）：授权集合逐条查 */
    private JSONObject toJson(ApiKeyDO k) {
        return toJson(k, null);
    }

    /**
     * 序列化：grantedApis 预取集合非空时直接使用（列表页批查路径），
     * 为 null 时单条回查（与历史行为一致）。
     */
    private JSONObject toJson(ApiKeyDO k, List<String> granted) {
        JSONObject json = new JSONObject();
        json.put("id", k.getId());
        json.put("name", k.getName());
        json.put("keyPrefix", k.getKeyPrefix());
        json.put("apiId", k.getApiId());
        json.put("status", k.getStatus());
        json.put("lastUsedAt", k.getLastUsedAt() != null ? k.getLastUsedAt().toString() : null);
        json.put("createdAt", k.getCreatedAt() != null ? k.getCreatedAt().toString() : null);
        json.put("expiresAt", k.getExpiresAt() != null ? k.getExpiresAt().toString() : null);
        // 授权集合（api_id 主授权 ∪ grants 多选），去重后的名称列表
        if (granted == null) {
            granted = new ArrayList<String>();
            if (k.getApiId() != null) {
                tech.smartboot.ferry.persistence.entity.ModelApiDO primary = modelApiMapper.selectById(k.getApiId());
                if (primary != null) {
                    granted.add(primary.getName());
                }
            }
            for (ApiKeyGrantDO g : apiKeyGrantMapper.selectByApiKey(k.getId())) {
                if (g.getApiName() != null && !granted.contains(g.getApiName())) {
                    granted.add(g.getApiName());
                }
            }
        }
        json.put("grantedApis", granted);
        return json;
    }

    public void setApiKeyMapper(ApiKeyMapper apiKeyMapper) {
        this.apiKeyMapper = apiKeyMapper;
    }

    public void setModelApiMapper(ModelApiMapper modelApiMapper) {
        this.modelApiMapper = modelApiMapper;
    }

    public void setApiKeyGrantMapper(ApiKeyGrantMapper apiKeyGrantMapper) {
        this.apiKeyGrantMapper = apiKeyGrantMapper;
    }

    public void setSessionFactory(SqlSessionFactory sessionFactory) {
        this.sessionFactory = sessionFactory;
    }


}

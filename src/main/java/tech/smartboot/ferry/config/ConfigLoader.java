/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.config;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tech.smartboot.ferry.protocol.Protocol;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * YAML -> 快照。所有校验都在这里做完：一处不对就抛 {@link ConfigException}，进程不带着坏配置启动。
 * <p>
 * 输入是 classpath 的 {@code feat.yaml}（业务配置在 {@code ferry:} 子树下，与框架配置同文件）。
 * 约束：这里只产出 {@link FerryConfig}，不做任何 IO 副作用（不建连接、不写文件）。
 */
public final class ConfigLoader {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    /** classpath 里的框架+业务合并配置文件（编译期 AOT 输入，运行期这里是种子与密钥来源） */
    private static final String FEAT_YAML = "/feat.yaml";

    private ConfigLoader() {
    }

    /**
     * 从 classpath 的 feat.yaml 读 {@code ferry:} 子树，解析为完整快照。
     * ferry 段缺失/为空即启动失败——这是业务配置的唯一入口。
     */
    public static FerryConfig loadFromFeatYaml() {
        Map<String, Object> ferry = readFerrySubtree();
        FerryConfig config = load(ferry);
        return config;
    }

    /**
     * 只解析 admin 段（管理面服务令牌永远来自 feat.yaml 的 {@code ferry.admin}——
     * 服务令牌不入业务库）。ferry.admin 缺省时返回关闭状态的 {@link AdminConfig}
     * （fail-closed：没配令牌就不接受 Bearer 调用；浏览器账户登录走 DB，不受影响）。
     * admin 段校验失败仍抛异常——配了但配错不能静默关掉令牌通道了事。
     */
    public static AdminConfig loadAdminFromFeatYaml() {
        Map<String, Object> ferry;
        try {
            ferry = readFerrySubtree();
        } catch (ConfigException e) {
            // feat.yaml 整体读不到/解析不了：保守关闭管理面，数据面照常服务
            return new AdminConfig(new ArrayList<String>());
        }
        if (!ferry.containsKey("admin")) {
            return new AdminConfig(new ArrayList<String>());
        }
        List<String> errors = new ArrayList<String>();
        AdminConfig admin = parseAdmin(ferry, errors);
        if (!errors.isEmpty()) {
            throw new ConfigException("admin 段校验失败: " + String.join("; ", errors));
        }
        return admin;
    }

    /**
     * 业务配置完整文本（顶层即 services / model-apis / admin）。
     * 与 {@link #loadFromFeatYaml()} 共用同一套解析校验。
     */
    public static FerryConfig load(String yamlText) {
        Map<String, Object> root;
        try {
            root = asMap(parseYaml(yamlText));
        } catch (ConfigException e) {
            throw e;
        } catch (Exception e) {
            throw new ConfigException("YAML 解析失败: " + e.getMessage(), e);
        }
        return load(root);
    }

    private static FerryConfig load(Map<String, Object> root) {
        if (root.isEmpty()) {
            throw new ConfigException("配置为空");
        }

        List<String> errors = new ArrayList<String>();
        rejectLegacySections(root, errors);

        Map<String, UpstreamConfig> services = new LinkedHashMap<String, UpstreamConfig>();
        List<Object> serviceList = asList(root.get("services"));
        if (serviceList.isEmpty()) {
            errors.add("services 不能为空");
        }
        for (int i = 0; i < serviceList.size(); i++) {
            String at = "services[" + i + "]";
            Map<String, Object> node = tryMap(serviceList.get(i), errors, at);
            if (node == null) {
                continue;
            }
            checkKeys(node, at, errors, "name", "protocol", "base-url", "api-key", "timeout", "max-concurrency");
            String name = str(node.get("name"), "");
            String baseUrl = str(node.get("base-url"), "");
            if (name.isEmpty()) {
                errors.add(at + ".name 不能为空");
                continue;
            }
            if (UpstreamConfig.RESERVED_NAME.equals(name)) {
                errors.add(at + ".name 不能叫 \"" + UpstreamConfig.RESERVED_NAME + "\"（用量统计的网关级保留行）");
                continue;
            }
            if (services.containsKey(name)) {
                errors.add(at + ".name 重复: " + name);
                continue;
            }
            if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
                errors.add(at + ".base-url 必须是 http(s) 地址: " + baseUrl);
                continue;
            }
            String protocol = str(node.get("protocol"), "openai");
            if (!Protocol.supported(protocol)) {
                errors.add(at + ".protocol 目前支持 openai / anthropic，不支持: " + protocol);
                continue;
            }
            int timeoutMs = durationMs(node.get("timeout"), 60000);
            int maxConcurrency = intVal(node.get("max-concurrency"), 500);
            if (timeoutMs <= 0) {
                errors.add(at + ".timeout 必须是正数（支持 ms / s / m）");
            }
            if (maxConcurrency <= 0) {
                errors.add(at + ".max-concurrency 必须是正整数");
            }
            if (timeoutMs <= 0 || maxConcurrency <= 0) {
                continue;
            }
            services.put(name, new UpstreamConfig(
                    name, protocol, baseUrl, str(node.get("api-key"), ""),
                    timeoutMs, maxConcurrency));
        }

        List<ModelApiConfig> modelApis = new ArrayList<ModelApiConfig>();
        List<Object> apiList = asList(root.get("model-apis"));
        if (apiList.isEmpty()) {
            errors.add("model-apis 不能为空（没有入口，流量无处可去）");
        }
        List<String> apiNames = new ArrayList<String>();
        List<String> basePaths = new ArrayList<String>();
        for (int i = 0; i < apiList.size(); i++) {
            String at = "model-apis[" + i + "]";
            ModelApiConfig api = parseModelApi(asMap(apiList.get(i)), at, services, errors, apiNames, basePaths);
            if (api != null) {
                modelApis.add(api);
            }
        }

        AdminConfig admin = parseAdmin(root, errors);

        if (!errors.isEmpty()) {
            StringBuilder sb = new StringBuilder("配置校验失败（").append(errors.size()).append(" 项）：");
            for (String error : errors) {
                sb.append("\n  - ").append(error);
            }
            throw new ConfigException(sb.toString());
        }

        FerryConfig config = new FerryConfig();
        config.populate(services, modelApis, admin);
        return config;
    }

    // ------------------------------------------------------------------ 管理面

    /**
     * 读 classpath 的 feat.yaml，取 {@code ferry:} 子树（业务配置）。
     * ferry 段缺失或非 map 结构 = 配置错误，直接抛——不静默当空配置。
     */
    private static Map<String, Object> readFerrySubtree() {
        Map<String, Object> root;
        try (InputStream in = ConfigLoader.class.getResourceAsStream(FEAT_YAML)) {
            if (in == null) {
                throw new ConfigException("classpath 缺少 feat.yaml（构建产物不完整）");
            }
            root = asMap(parseYaml(new String(readAll(in), UTF8)));
        } catch (ConfigException e) {
            throw e;
        } catch (IOException e) {
            throw new ConfigException("读取 feat.yaml 失败: " + e.getMessage(), e);
        }
        if (!root.containsKey("ferry")) {
            throw new ConfigException("feat.yaml 缺少 ferry 段（业务配置）");
        }
        return asMap(root.get("ferry"));
    }

    private static Object parseYaml(String text) {
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        Reader reader = new InputStreamReader(new ByteArrayInputStream(text.getBytes(UTF8)), UTF8);
        return yaml.load(reader);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) >= 0) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    /**
     * admin 段可整体缺省（服务令牌通道关闭）。只认 api-keys 一个字段
     * （服务令牌；管理员账户在 DB admin_users 表，不在配置里）。
     */
    private static AdminConfig parseAdmin(Map<String, Object> root, List<String> errors) {
        if (!root.containsKey("admin")) {
            return new AdminConfig(new ArrayList<String>());
        }
        Map<String, Object> node = asMap(root.get("admin"));
        checkKeys(node, "admin", errors, "api-keys");
        List<String> apiKeys = new ArrayList<String>();
        List<Object> apiKeyList = asList(node.get("api-keys"));
        for (int i = 0; i < apiKeyList.size(); i++) {
            String key = str(apiKeyList.get(i), "");
            if (key.isEmpty()) {
                errors.add("admin.api-keys[" + i + "] 不能为空字符串");
                continue;
            }
            if (apiKeys.contains(key)) {
                errors.add("admin.api-keys[" + i + "] 重复");
                continue;
            }
            apiKeys.add(key);
        }
        return new AdminConfig(apiKeys);
    }

    // ------------------------------------------------------------------ 模型 API

    private static ModelApiConfig parseModelApi(Map<String, Object> node, String at,
                                                Map<String, UpstreamConfig> services, List<String> errors,
                                                List<String> apiNames, List<String> basePaths) {
        checkKeys(node, at, errors, "name", "protocol", "base-path", "api-keys", "models", "fallback");
        String name = str(node.get("name"), "");
        if (name.isEmpty()) {
            errors.add(at + ".name 不能为空");
            return null;
        }
        if (apiNames.contains(name)) {
            errors.add(at + ".name 重复: " + name);
            return null;
        }
        apiNames.add(name);

        String basePath = str(node.get("base-path"), "/");
        if (!basePath.startsWith("/")) {
            errors.add(at + ".base-path 必须以 / 开头: " + basePath);
            return null;
        }
        String normalized = ModelApiConfig.normalize(basePath);
        // 路径唯一性（阿里云同款）：同一 base-path 只能归属一个模型 API
        if (basePaths.contains(normalized)) {
            errors.add(at + ".base-path 重复: " + basePath + "（同一入口路径只能归属一个模型 API）");
            return null;
        }
        basePaths.add(normalized);

        String protocol = str(node.get("protocol"), "openai");
        if (!Protocol.supported(protocol)) {
            errors.add(at + ".protocol 目前支持 openai / anthropic，不支持: " + protocol);
        }

        // 消费者 apiKey：空列表/缺省 = 不鉴权。错误信息只露前 4 位，密钥全文不进日志
        List<String> apiKeys = new ArrayList<String>();
        List<Object> apiKeyList = asList(node.get("api-keys"));
        for (int j = 0; j < apiKeyList.size(); j++) {
            String key = str(apiKeyList.get(j), "");
            if (key.isEmpty()) {
                errors.add(at + ".api-keys[" + j + "] 不能为空字符串");
                continue;
            }
            if (apiKeys.contains(key)) {
                errors.add(at + ".api-keys[" + j + "] 重复: " + mask(key));
                continue;
            }
            apiKeys.add(key);
        }

        List<ModelConfig> models = new ArrayList<ModelConfig>();
        List<Object> modelList = asList(node.get("models"));
        if (modelList.isEmpty()) {
            errors.add(at + ".models 不能为空（没有模型条目，请求里的 model 无处可路由）");
            return null;
        }
        List<String> modelNames = new ArrayList<String>();
        for (int j = 0; j < modelList.size(); j++) {
            String mat = at + ".models[" + j + "]";
            Map<String, Object> mnode = tryMap(modelList.get(j), errors, mat);
            if (mnode == null) {
                continue;
            }
            checkKeys(mnode, mat, errors, "name", "providers");
            String modelName = str(mnode.get("name"), "");
            if (modelName.isEmpty()) {
                errors.add(mat + ".name 不能为空");
                continue;
            }
            if (modelNames.contains(modelName)) {
                errors.add(mat + ".name 重复: " + modelName);
                continue;
            }
            modelNames.add(modelName);

            List<RouteStrategy> variants = new ArrayList<RouteStrategy>();
            List<Object> variantList = asList(mnode.get("providers"));
            if (variantList.isEmpty()) {
                errors.add(mat + ".providers 不能为空（一个变体都没有的模型接不住流量）");
                continue;
            }
            List<String> variantKeys = new ArrayList<String>();
            boolean hasPositiveWeight = false;
            for (int k = 0; k < variantList.size(); k++) {
                String vat = mat + ".providers[" + k + "]";
                Map<String, Object> vnode = tryMap(variantList.get(k), errors, vat);
                if (vnode == null) {
                    continue;
                }
                checkKeys(vnode, vat, errors, "service", "model", "weight");
                String serviceName = str(vnode.get("service"), "");
                UpstreamConfig service = services.get(serviceName);
                if (service == null) {
                    errors.add(vat + ".service 未定义: " + serviceName);
                    continue;
                }
                // 上游真实模型名，省略则与模型条目同名（透传语义）
                String upstreamModel = str(vnode.get("model"), modelName);
                String variantKey = serviceName + '|' + upstreamModel;
                if (variantKeys.contains(variantKey)) {
                    errors.add(vat + " 重复: " + serviceName + " 已用 " + upstreamModel + " 提供该模型");
                    continue;
                }
                variantKeys.add(variantKey);
                int weight = intVal(vnode.get("weight"), 100);
                if (weight < 0) {
                    errors.add(vat + ".weight 必须是非负整数");
                } else if (weight > 0) {
                    hasPositiveWeight = true;
                }
                variants.add(new RouteStrategy(serviceName, upstreamModel, weight));
            }
            if (!variants.isEmpty() && !hasPositiveWeight) {
                errors.add(mat + ".providers 至少需要一个 weight 大于 0 的变体");
            }
            models.add(new ModelConfig(modelName, variants));
        }

        List<FallbackConfig> fallback = new ArrayList<FallbackConfig>();
        List<Object> fallbackList = asList(node.get("fallback"));
        List<String> fallbackKeys = new ArrayList<String>();
        for (int j = 0; j < fallbackList.size(); j++) {
            String fat = at + ".fallback[" + j + "]";
            Map<String, Object> fnode = tryMap(fallbackList.get(j), errors, fat);
            if (fnode == null) {
                continue;
            }
            checkKeys(fnode, fat, errors, "service", "model");
            String serviceName = str(fnode.get("service"), "");
            UpstreamConfig service = services.get(serviceName);
            if (service == null) {
                errors.add(fat + ".service 未定义: " + serviceName);
                continue;
            }
            // model 省略 = 沿用客户端请求的模型名
            String model = str(fnode.get("model"), "");
            String fallbackKey = serviceName + '|' + model;
            if (fallbackKeys.contains(fallbackKey)) {
                errors.add(fat + " 重复: " + service + " / " + (model.isEmpty() ? "(透传)" : model));
                continue;
            }
            fallbackKeys.add(fallbackKey);
            fallback.add(new FallbackConfig(serviceName, model));
        }

        // YAML 语义：配置了至少一个 api-key 才启用鉴权（缺省/空 = 不鉴权）
        return new ModelApiConfig(name, protocol, basePath, !apiKeys.isEmpty(), apiKeys, models, fallback);
    }

    /**
     * 报错时指认"是哪一个 key"但不泄露全文：前 4 位 + 掩码。
     */
    private static String mask(String key) {
        return key.length() <= 4 ? "****" : key.substring(0, 4) + "****";
    }

    // ------------------------------------------------------------------ 废弃段

    /**
     * 旧结构出现在 ferry 段会被静默忽略——用户以为生效实际没生效，
     * 比缺功能更糟。一律显式报错并指路。
     */
    private static void rejectLegacySections(Map<String, Object> root, List<String> errors) {
        if (root.containsKey("server")) {
            errors.add("server 段不属于 ferry 业务配置：监听参数在 feat.yaml 顶层 server 段");
        }
        if (root.containsKey("routes")) {
            errors.add("routes 段已移除：入口与路由配置在 model-apis 上（base-path / models / fallback）");
        }
        if (root.containsKey("providers")) {
            errors.add("providers 段已改名为 services（对标阿里云 AI 网关的\"创建服务\"）");
        }
        if (root.containsKey("models")) {
            errors.add("顶层 models 段已并入 model-apis（模型条目挂在入口之下）");
        }
    }

    // ------------------------------------------------------------------ 取值

    /**
     * 支持 {@code 500ms} / {@code 60s} / {@code 2m}，纯数字按毫秒处理。
     */
    static int durationMs(Object o, int def) {
        if (o == null) {
            return def;
        }
        String text = String.valueOf(o).trim().toLowerCase();
        try {
            double millis;
            if (text.endsWith("ms")) {
                millis = Double.parseDouble(text.substring(0, text.length() - 2));
            } else if (text.endsWith("s")) {
                millis = Double.parseDouble(text.substring(0, text.length() - 1)) * 1000D;
            } else if (text.endsWith("m")) {
                millis = Double.parseDouble(text.substring(0, text.length() - 1)) * 60000D;
            } else {
                millis = Double.parseDouble(text);
            }
            if (millis <= 0 || millis > Integer.MAX_VALUE || millis != millis) {
                return -1;
            }
            return (int) millis;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        if (o == null) {
            return new LinkedHashMap<String, Object>();
        }
        if (!(o instanceof Map)) {
            throw new ConfigException("期望 map 结构，实际是: " + o.getClass().getSimpleName());
        }
        return (Map<String, Object>) o;
    }

    /**
     * 字段名拼错会静默落到默认值（{@code time-out} 写成不认识的名字，超时就悄悄变成 60s），
     * 而这类错误在运行期只表现为"偶发超时"，几乎查不出来。所以宁可启动失败。
     */
    private static void checkKeys(Map<String, Object> node, String at, List<String> errors, String... allowed) {
        List<String> allowedList = Arrays.asList(allowed);
        for (String key : node.keySet()) {
            if (!allowedList.contains(key)) {
                errors.add(at + " 存在未知字段: " + key + "（可用: " + allowedList + "）");
            }
        }
    }

    private static Map<String, Object> tryMap(Object o, List<String> errors, String at) {
        if (!(o instanceof Map)) {
            errors.add(at + " 必须是 map 结构");
            return null;
        }
        return asMap(o);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        if (!(o instanceof List)) {
            return new ArrayList<Object>();
        }
        return (List<Object>) o;
    }

    private static String str(Object o, String def) {
        return o == null ? def : String.valueOf(o).trim();
    }

    private static int intVal(Object o, int def) {
        if (o instanceof Number) {
            double numeric = ((Number) o).doubleValue();
            if (numeric != Math.rint(numeric) || numeric > Integer.MAX_VALUE || numeric < Integer.MIN_VALUE) {
                return -1;
            }
            return (int) numeric;
        }
        try {
            return o == null ? def : Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}

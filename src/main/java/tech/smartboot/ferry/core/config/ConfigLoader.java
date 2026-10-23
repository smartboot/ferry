/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织特别许可，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.core.config;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * YAML -> 快照。所有校验都在这里做完：一处不对就抛 {@link ConfigException}，进程不带着坏配置启动。
 * <p>
 * 约束：这里只产出 {@link FerryConfig}，不做任何 IO 副作用（不建连接、不写文件）。
 * 所以它可以被直接在单测里 {@code load(String)}。
 */
public final class ConfigLoader {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String DEFAULT_STRATEGY = "weight";
    private static final List<String> STRATEGIES = Arrays.asList(
            "weight", "latency-first", "canary", "priority");

    private ConfigLoader() {
    }

    public static FerryConfig loadFile(Path path) {
        try {
            return load(new String(Files.readAllBytes(path), UTF8));
        } catch (IOException e) {
            throw new ConfigException("读取配置文件失败: " + path + " -> " + e.getMessage(), e);
        }
    }

    public static FerryConfig load(String yamlText) {
        Map<String, Object> root;
        try {
            Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
            Reader reader = new InputStreamReader(new ByteArrayInputStream(yamlText.getBytes(UTF8)), UTF8);
            root = asMap(yaml.load(reader));
        } catch (ConfigException e) {
            throw e;
        } catch (Exception e) {
            throw new ConfigException("YAML 解析失败: " + e.getMessage(), e);
        }
        if (root.isEmpty()) {
            throw new ConfigException("配置文件为空");
        }

        List<String> errors = new ArrayList<String>();

        // 监听参数属于 feat.yaml（框架配置）。留在这里会被静默忽略，
        // 用户以为改了端口实际没改——所以显式报错，指路到 feat.yaml。
        if (root.containsKey("server")) {
            errors.add("server 段不属于 ferry.yaml：监听参数（port / host）在 feat.yaml 的 server 段配置");
        }
        // 旧结构的路由段。路由策略与降级现在配在模型条目上（models[].strategy / fallback），
        // routes 会被静默忽略——同样显式报错指路。
        if (root.containsKey("routes")) {
            errors.add("routes 段已移除：路由策略与降级链配置在 models 条目上（strategy / fallback）");
        }

        Map<String, ProviderConfig> providers = new LinkedHashMap<String, ProviderConfig>();
        List<Object> providerList = asList(root.get("providers"));
        if (providerList.isEmpty()) {
            errors.add("providers 不能为空");
        }
        for (int i = 0; i < providerList.size(); i++) {
            String at = "providers[" + i + "]";
            Map<String, Object> node = tryMap(providerList.get(i), errors, at);
            if (node == null) {
                continue;
            }
            checkKeys(node, at, errors, "name", "spec", "base-url", "api-key", "timeout", "max-concurrency");
            String name = str(node.get("name"), "");
            String baseUrl = str(node.get("base-url"), "");
            if (name.isEmpty()) {
                errors.add(at + ".name 不能为空");
                continue;
            }
            if (providers.containsKey(name)) {
                errors.add(at + ".name 重复: " + name);
                continue;
            }
            if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
                errors.add(at + ".base-url 必须是 http(s) 地址: " + baseUrl);
                continue;
            }
            String spec = str(node.get("spec"), "openai");
            if (!"openai".equals(spec)) {
                errors.add(at + ".spec 目前只支持 openai（请求体按 OpenAI 结构透传，"
                        + "接 " + spec + " 需要先做消息体映射，见 docs/03 §3.5）");
                continue;
            }
            providers.put(name, new ProviderConfig(
                    name,
                    spec,
                    baseUrl,
                    str(node.get("api-key"), ""),
                    durationMs(node.get("timeout"), 60000),
                    intVal(node.get("max-concurrency"), 500)));
        }

        List<ModelConfig> models = new ArrayList<ModelConfig>();
        List<Object> modelList = asList(root.get("models"));
        if (modelList.isEmpty()) {
            errors.add("models 不能为空（没有模型条目，请求里的 model 无处可路由）");
        }
        for (int i = 0; i < modelList.size(); i++) {
            String at = "models[" + i + "]";
            Map<String, Object> node = tryMap(modelList.get(i), errors, at);
            if (node == null) {
                continue;
            }
            checkKeys(node, at, errors, "name", "strategy", "fallback", "variants");
            String name = str(node.get("name"), "");
            if (name.isEmpty()) {
                errors.add(at + ".name 不能为空");
                continue;
            }
            String strategy = str(node.get("strategy"), DEFAULT_STRATEGY);
            if (!STRATEGIES.contains(strategy)) {
                errors.add(at + ".strategy 非法: " + strategy + "（可用: " + STRATEGIES + "）");
            }
            List<String> fallback = stringList(node.get("fallback"));

            List<VariantConfig> variants = new ArrayList<VariantConfig>();
            List<Object> variantList = asList(node.get("variants"));
            if (variantList.isEmpty()) {
                errors.add(at + ".variants 不能为空（一个变体都没有的模型接不住流量）");
                continue;
            }
            List<String> variantKeys = new ArrayList<String>();
            for (int j = 0; j < variantList.size(); j++) {
                String vat = at + ".variants[" + j + "]";
                Map<String, Object> vnode = tryMap(variantList.get(j), errors, vat);
                if (vnode == null) {
                    continue;
                }
                checkKeys(vnode, vat, errors, "provider", "model", "weight");
                String providerName = str(vnode.get("provider"), "");
                ProviderConfig provider = providers.get(providerName);
                if (provider == null) {
                    errors.add(vat + ".provider 未定义: " + providerName);
                    continue;
                }
                // 上游真实模型名，省略则与模型条目同名
                String upstreamModel = str(vnode.get("model"), name);
                String variantKey = providerName + '|' + upstreamModel;
                if (variantKeys.contains(variantKey)) {
                    errors.add(vat + " 重复: " + providerName + " 已用 " + upstreamModel + " 提供该模型");
                    continue;
                }
                variantKeys.add(variantKey);
                int weight = intVal(vnode.get("weight"), 100);
                if (weight < 0) {
                    errors.add(vat + ".weight 不能为负数");
                }
                variants.add(new VariantConfig(provider, upstreamModel, weight));
            }
            models.add(new ModelConfig(name, strategy, fallback, variants));
        }

        // fallback 引用的模型条目必须存在。收尾做：模型可以定义在引用之后。
        Map<String, ModelConfig> byName = new LinkedHashMap<String, ModelConfig>();
        for (ModelConfig model : models) {
            byName.put(model.name(), model);
        }
        for (ModelConfig model : models) {
            for (String fallbackModel : model.fallback()) {
                if (!byName.containsKey(fallbackModel)) {
                    errors.add("models[" + model.name() + "].fallback 引用的模型未定义: " + fallbackModel);
                }
            }
        }

        if (!errors.isEmpty()) {
            StringBuilder sb = new StringBuilder("配置校验失败（").append(errors.size()).append(" 项）：");
            for (String error : errors) {
                sb.append("\n  - ").append(error);
            }
            throw new ConfigException(sb.toString());
        }

        return new FerryConfig(providers, models);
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
            if (text.endsWith("ms")) {
                return Integer.parseInt(text.substring(0, text.length() - 2));
            }
            if (text.endsWith("s")) {
                return (int) (Double.parseDouble(text.substring(0, text.length() - 1)) * 1000);
            }
            if (text.endsWith("m")) {
                return (int) (Double.parseDouble(text.substring(0, text.length() - 1)) * 60000);
            }
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return def;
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

    private static List<String> stringList(Object o) {
        List<String> list = new ArrayList<String>();
        for (Object item : asList(o)) {
            String v = str(item, "");
            if (!v.isEmpty()) {
                list.add(v);
            }
        }
        return list;
    }

    private static String str(Object o, String def) {
        return o == null ? def : String.valueOf(o).trim();
    }

    private static int intVal(Object o, int def) {
        if (o instanceof Number) {
            return ((Number) o).intValue();
        }
        try {
            return o == null ? def : Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}

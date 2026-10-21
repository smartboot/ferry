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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * YAML -> 快照。所有校验都在这里做完：一处不对就抛 {@link ConfigException}，进程不带着坏配置启动。
 * <p>
 * 约束：这里只产出 {@link FerryConfig}，不做任何 IO 副作用（不建连接、不写文件）。
 * 所以它可以被直接在单测里 {@code load(String)}。
 */
public final class ConfigLoader {
    private static final Pattern ENV_PATTERN = Pattern.compile("\\$\\{([A-Za-z0-9_]+)}");
    private static final Charset UTF8 = Charset.forName("UTF-8");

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

        Map<String, Object> server = asMap(root.get("server"));
        checkKeys(server, "server", errors, "port", "host", "max-body-size");
        int port = intVal(server.get("port"), 8080);
        if (port <= 0 || port > 65535) {
            errors.add("server.port 非法: " + port);
        }
        String host = str(server.get("host"), "0.0.0.0");
        int maxBodySize = sizeBytes(server.get("max-body-size"), 8 * 1024 * 1024);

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
            checkKeys(node, at, errors, "name", "spec", "base-url", "api-key", "models",
                    "weight", "price", "timeout", "max-concurrency");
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
            List<String> models = stringList(node.get("models"));
            if (models.isEmpty()) {
                errors.add(at + ".models 不能为空（不知道这个 provider 提供哪些模型就无法路由）");
                continue;
            }
            String spec = str(node.get("spec"), "openai");
            if (!"openai".equals(spec)) {
                errors.add(at + ".spec 目前只支持 openai（请求体按 OpenAI 结构透传，"
                        + "接 " + spec + " 需要先做消息体映射，见 docs/03 §3.5）");
                continue;
            }
            Map<String, Object> price = asMap(node.get("price"));
            checkKeys(price, at + ".price", errors, "input", "output");
            int weight = intVal(node.get("weight"), 100);
            if (weight < 0) {
                errors.add(at + ".weight 不能为负数");
            }
            providers.put(name, new ProviderConfig(
                    name,
                    spec,
                    baseUrl,
                    resolve(str(node.get("api-key"), ""), errors, at + ".api-key"),
                    models,
                    weight,
                    doubleVal(price.get("input"), 0D),
                    doubleVal(price.get("output"), 0D),
                    durationMs(node.get("timeout"), 60000),
                    intVal(node.get("max-concurrency"), 500)));
        }

        List<RouteConfig> routes = new ArrayList<RouteConfig>();
        List<Object> routeList = asList(root.get("routes"));
        for (int i = 0; i < routeList.size(); i++) {
            String at = "routes[" + i + "]";
            Map<String, Object> node = tryMap(routeList.get(i), errors, at);
            if (node == null) {
                continue;
            }
            checkKeys(node, at, errors, "name", "match", "model", "strategy", "fallback");
            String name = str(node.get("name"), "route-" + i);
            Map<String, Object> match = asMap(node.get("match"));
            checkKeys(match, at + ".match", errors, "path", "model", "header");
            String path = str(match.get("path"), "/*");
            String matchModel = str(match.get("model"), "");
            Map<String, Object> headerNode = asMap(match.get("header"));
            Map<String, String> headers = new LinkedHashMap<String, String>();
            for (Map.Entry<String, Object> e : headerNode.entrySet()) {
                headers.put(e.getKey().toLowerCase(), str(e.getValue(), ""));
            }
            String model = str(node.get("model"), "");
            if (model.isEmpty()) {
                errors.add(at + ".model 不能为空");
                continue;
            }
            String strategy = str(node.get("strategy"), "cost-first");
            List<String> fallback = stringList(node.get("fallback"));
            for (String providerName : fallback) {
                if (!providers.containsKey(providerName)) {
                    errors.add(at + ".fallback 中的 provider 未定义: " + providerName);
                }
            }
            routes.add(new RouteConfig(name, path, headers, matchModel, model, strategy, fallback));
        }

        if (!errors.isEmpty()) {
            StringBuilder sb = new StringBuilder("配置校验失败（").append(errors.size()).append(" 项）：");
            for (String error : errors) {
                sb.append("\n  - ").append(error);
            }
            throw new ConfigException(sb.toString());
        }

        return new FerryConfig(port, host, maxBodySize, providers, routes);
    }

    // ------------------------------------------------------------------ 取值

    /**
     * {@code ${ENV_VAR}} 必须能解析到，否则视为配置错误。
     * 静默留空的结果是运行期一堆 401，排查成本远高于启动失败。
     */
    private static String resolve(String value, List<String> errors, String at) {
        if (value == null || value.indexOf("${") < 0) {
            return value;
        }
        Matcher matcher = ENV_PATTERN.matcher(value);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String env = matcher.group(1);
            String v = System.getenv(env);
            if (v == null) {
                errors.add(at + " 引用的环境变量未设置: " + env);
                v = "";
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(v));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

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

    /**
     * 支持 {@code 8MB} / {@code 512KB}，纯数字按字节处理。
     */
    static int sizeBytes(Object o, int def) {
        if (o == null) {
            return def;
        }
        String text = String.valueOf(o).trim().toUpperCase();
        try {
            if (text.endsWith("MB")) {
                return (int) (Double.parseDouble(text.substring(0, text.length() - 2)) * 1024 * 1024);
            }
            if (text.endsWith("KB")) {
                return (int) (Double.parseDouble(text.substring(0, text.length() - 2)) * 1024);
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

    private static double doubleVal(Object o, double def) {
        if (o instanceof Number) {
            return ((Number) o).doubleValue();
        }
        try {
            return o == null ? def : Double.parseDouble(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }
}

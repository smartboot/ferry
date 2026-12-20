/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.security;

import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 消费者 key 的审计指纹：sha256 前 8 位十六进制。日志与指标里只出现它——
 * 能区分"是哪把 key"，不能反推原文。
 */
public final class KeyHasher {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private KeyHasher() {
    }

    /**
     * 从 {@code Authorization} 头取 Bearer 凭证（无 Bearer 前缀时取原值，缺失返回空串）。
     * 入口层鉴权与消费者归因指纹共用同一解析口径。
     */
    public static String bearer(String authorization) {
        if (authorization == null) {
            return "";
        }
        String v = authorization.trim();
        if (v.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return v.substring(7).trim();
        }
        return v;
    }

    /**
     * key 为 null 或空返回 null（入口未启用鉴权，无法归因）。
     */
    public static String hash(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        byte[] digest = digest(key);
        StringBuilder sb = new StringBuilder(8);
        for (int i = 0; i < 4; i++) {
            sb.append(HEX[(digest[i] >> 4) & 0xf]).append(HEX[digest[i] & 0xf]);
        }
        return sb.toString();
    }

    /**
     * 全量 SHA-256 hex（DB 存储鉴权用；{@link #hash} 只取前 8 位用于日志）。
     */
    public static String sha256Hex(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        byte[] digest = digest(key);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) {
            sb.append(HEX[(b >> 4) & 0xf]).append(HEX[b & 0xf]);
        }
        return sb.toString();
    }

    private static byte[] digest(String key) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(key.getBytes(UTF8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}

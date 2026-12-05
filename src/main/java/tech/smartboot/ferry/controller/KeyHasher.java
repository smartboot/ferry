/*
 *  Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 *  企业用户未经smartboot组织，需遵循Apache-2.0开源协议合理合法使用本项目。
 */

package tech.smartboot.ferry.controller;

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
     * key 为 null 或空返回 null（入口未启用鉴权，无法归因）。
     */
    public static String hash(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(UTF8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                sb.append(HEX[(digest[i] >> 4) & 0xf]).append(HEX[digest[i] & 0xf]);
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // JDK 必带 SHA-256；到这一步说明 JVM 有问题，直接失败比静默丢审计好
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}

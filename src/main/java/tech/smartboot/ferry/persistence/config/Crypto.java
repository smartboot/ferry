package tech.smartboot.ferry.persistence.config;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * AES-256-GCM 加解密（供应商 API Key 存储用）。
 * <p>
 * 密钥优先从环境变量 {@code FERRY_ENCRYPTION_KEY} 读取（32 字节 hex）。
 * <p>
 * 未配置时使用<b>内置开发密钥</b>（公开于源码，只适合本地调试）：加密形态不变、
 * 但对持有 DB 文件/源码的人等效明文。启动时会打一条 WARN 提醒；生产部署必须
 * 配置该环境变量——更换密钥后既有密文无法解密（会以空 key 装载配置），需要
 * 重新录入 provider 的 api-key。
 */
public final class Crypto {
    private static final String ALGORITHM = "AES";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_IV_BYTES = 12;

    private static final SecretKey SECRET_KEY;

    static {
        String hex = System.getenv("FERRY_ENCRYPTION_KEY");
        if (hex == null || hex.trim().isEmpty()) {
            System.err.println("[WARN] FERRY_ENCRYPTION_KEY 未配置，供应商密钥使用内置开发密钥加密"
                    + "（对持有源码/DB 文件者等效明文）。生产环境必须配置 32 字节 hex 的独立密钥。");
            hex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f";
        }
        byte[] keyBytes = hexToBytes(hex);
        if (keyBytes.length != 32) {
            throw new IllegalStateException("FERRY_ENCRYPTION_KEY 必须是 32 字节（64 位 hex 字符），"
                    + "当前 " + keyBytes.length + " 字节");
        }
        SECRET_KEY = new SecretKeySpec(keyBytes, ALGORITHM);
    }

    private Crypto() {}

    public static String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) {
            return null;
        }
        try {
            byte[] iv = new byte[GCM_IV_BYTES];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, SECRET_KEY, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            ByteBuffer buffer = ByteBuffer.allocate(iv.length + ciphertext.length);
            buffer.put(iv);
            buffer.put(ciphertext);
            return Base64.getEncoder().encodeToString(buffer.array());
        } catch (Exception e) {
            throw new RuntimeException("加密失败", e);
        }
    }

    public static String decrypt(String ciphertext) {
        if (ciphertext == null || ciphertext.isEmpty()) {
            return null;
        }
        try {
            byte[] buffer = Base64.getDecoder().decode(ciphertext);
            ByteBuffer byteBuffer = ByteBuffer.wrap(buffer);
            byte[] iv = new byte[GCM_IV_BYTES];
            byteBuffer.get(iv);
            byte[] ciphertextBytes = new byte[byteBuffer.remaining()];
            byteBuffer.get(ciphertextBytes);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, SECRET_KEY, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plaintext = cipher.doFinal(ciphertextBytes);
            return new String(plaintext, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException("解密失败", e);
        }
    }

    private static byte[] hexToBytes(String hex) {
        int len = hex.length();
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            data[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return data;
    }
}

package com.example.backend.common.util;

import lombok.extern.slf4j.Slf4j;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 手机号AES加密工具
 * 用于敏感手机号加密存储与脱敏展示
 */
@Slf4j
public class PhoneEncryptUtil {

    private static final String ALGORITHM = "AES";
    private static final String TRANSFORMATION = "AES/ECB/PKCS5Padding";

    /**
     * AES加密（手机号 → 密文Base64）
     *
     * <p><b>加密失败返回 null，绝不返回明文</b>（2026-10-30 修）。
     * 原来这里 catch 之后 {@code return plainPhone;}，等于把 11 位手机号当成"密文"交回去 ——
     * 调用方（写通知日志）以为已经加密，实际库里躺的是明文，一旦密钥配错（比如沿用
     * {@code .env.example} 里那个 30 字节占位符，AES 只认 16/24/32 字节）就会静默泄露。
     * 现在失败即返回 null，由调用方决定降级（{@code sms_notification_log.phone} 允许 NULL）。</p>
     *
     * @param plainPhone 明文手机号
     * @param key        AES密钥（16/24/32字节）
     * @return Base64编码的密文；入参为空时原样返回；加密失败返回 null
     */
    public static String encrypt(String plainPhone, String key) {
        if (plainPhone == null || plainPhone.isEmpty()) {
            return plainPhone;
        }
        try {
            SecretKeySpec secretKey = new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), ALGORITHM);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey);
            byte[] encrypted = cipher.doFinal(plainPhone.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(encrypted);
        } catch (Exception e) {
            log.error("手机号AES加密失败，本次不落库手机号（检查 PHONE_ENCRYPT_KEY 是否为 16/24/32 字节）", e);
            return null;
        }
    }

    /**
     * AES解密（密文Base64 → 明文手机号）
     *
     * @param encryptedPhone Base64编码的密文
     * @param key            AES密钥（16字节）
     * @return 明文手机号，解密失败返回原文（兼容历史明文数据）
     */
    public static String decrypt(String encryptedPhone, String key) {
        if (encryptedPhone == null || encryptedPhone.isEmpty()) {
            return encryptedPhone;
        }
        try {
            SecretKeySpec secretKey = new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), ALGORITHM);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, secretKey);
            byte[] decoded = Base64.getDecoder().decode(encryptedPhone);
            byte[] decrypted = cipher.doFinal(decoded);
            return new String(decrypted, StandardCharsets.UTF_8);
        } catch (Exception e) {
            // 解密失败说明是历史明文数据，直接返回原文
            log.debug("手机号解密失败，可能为历史明文数据: {}", e.getMessage());
            return encryptedPhone;
        }
    }

    /**
     * 手机号脱敏：138****1234
     *
     * @param phone 明文手机号
     * @return 脱敏后的手机号
     */
    public static String mask(String phone) {
        if (phone == null || phone.length() < 7) {
            return phone;
        }
        // 国内手机号11位：前3后4
        if (phone.length() == 11) {
            return phone.substring(0, 3) + "****" + phone.substring(7);
        }
        // 其他长度：保留前3后2
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 2);
    }
}

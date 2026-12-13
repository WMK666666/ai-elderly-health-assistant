package com.example.backend.common.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * 手机号加解密的底线契约。
 *
 * <p>这里钉住一条硬要求：加密函数<b>不许</b>在失败时把明文原样当成密文返回。
 * 一旦返回明文，调用方（写通知日志）会以为已经加密，实际却把 11 位手机号写进了库。</p>
 */
class PhoneEncryptUtilTest {

    /** {@code .env} / {@code .env.example} 里的默认占位符，正好 30 字节。 */
    private static final String DEFAULT_ENV_KEY = "replace-with-16-or-32-byte-key";

    private static final String PLAIN = "13800138000";

    @Test
    @DisplayName("非法密钥长度加密时不许把明文原样返回")
    void encryptMustNotReturnPlaintextWhenKeyLengthIsInvalid() {
        assertEquals(30, DEFAULT_ENV_KEY.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
                "默认占位符长度变了，这条用例的前提要跟着改");
        String result = PhoneEncryptUtil.encrypt(PLAIN, DEFAULT_ENV_KEY);
        assertNotEquals(PLAIN, result,
                "密钥长度不是 16/24/32 时 AES 会抛异常，加密函数把它吞掉后返回了明文");
    }

    @Test
    @DisplayName("16 字节密钥可以正常加解密")
    void encryptDecryptRoundTripWithValidKey() {
        String key = "0123456789abcdef";
        String encrypted = PhoneEncryptUtil.encrypt(PLAIN, key);
        assertNotEquals(PLAIN, encrypted, "合法密钥下加密结果不应等于明文");
        assertEquals(PLAIN, PhoneEncryptUtil.decrypt(encrypted, key), "解密应还原出原文");
    }

    @Test
    @DisplayName("32 字节密钥可以正常加解密")
    void encryptDecryptRoundTripWith32ByteKey() {
        String key = "0123456789abcdef0123456789abcdef";
        String encrypted = PhoneEncryptUtil.encrypt(PLAIN, key);
        assertNotEquals(PLAIN, encrypted);
        assertEquals(PLAIN, PhoneEncryptUtil.decrypt(encrypted, key));
    }
}

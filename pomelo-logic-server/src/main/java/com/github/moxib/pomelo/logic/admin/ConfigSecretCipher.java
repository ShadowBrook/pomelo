package com.github.moxib.pomelo.logic.admin;

import com.github.moxib.pomelo.config.ConfigHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 动态配置敏感字段（AI API Key、OSS Secret Key）落库加密工具（AES-256-GCM）。
 * <p>
 * 密文格式：{@code enc:v1:<base64(12字节IV || 密文+16字节GCM标签)>}。
 * 未配置 {@code config.encryptionKey}（环境变量 {@code POMELO_CONFIG_ENCRYPTION_KEY}）时，
 * 保持明文兼容并打印一次告警；读取历史明文行时自动透传，下次保存即升级为密文。
 */
public final class ConfigSecretCipher {

  private static final Logger LOG = LoggerFactory.getLogger(ConfigSecretCipher.class);

  static final String PREFIX = "enc:v1:";
  private static final String TRANSFORMATION = "AES/GCM/NoPadding";
  private static final int IV_LENGTH = 12;
  private static final int TAG_BITS = 128;

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final AtomicBoolean WARNED_NO_KEY = new AtomicBoolean(false);

  private final SecretKey key;

  public static ConfigSecretCipher fromConfig() {
    String rawKey = ConfigHolder.getString("config.encryptionKey", "");
    return new ConfigSecretCipher(rawKey);
  }

  public ConfigSecretCipher(String masterSecret) {
    if (masterSecret == null || masterSecret.isBlank()) {
      this.key = null;
    } else {
      this.key = deriveKey(masterSecret.trim());
    }
  }

  public boolean enabled() {
    return key != null;
  }

  public String encrypt(String plaintext) {
    if (plaintext == null || plaintext.isEmpty() || plaintext.startsWith(PREFIX)) {
      return plaintext;
    }
    if (key == null) {
      if (WARNED_NO_KEY.compareAndSet(false, true)) {
        LOG.warn("未配置 config.encryptionKey（POMELO_CONFIG_ENCRYPTION_KEY），动态配置敏感字段将以明文落库；生产环境请务必配置");
      }
      return plaintext;
    }
    try {
      byte[] iv = new byte[IV_LENGTH];
      RANDOM.nextBytes(iv);
      Cipher cipher = Cipher.getInstance(TRANSFORMATION);
      cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
      byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
      byte[] combined = new byte[iv.length + encrypted.length];
      System.arraycopy(iv, 0, combined, 0, iv.length);
      System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
      return PREFIX + Base64.getEncoder().encodeToString(combined);
    } catch (Exception e) {
      throw new IllegalStateException("动态配置敏感字段加密失败", e);
    }
  }

  public String decrypt(String stored) {
    if (stored == null || !stored.startsWith(PREFIX)) {
      return stored;
    }
    if (key == null) {
      throw new IllegalStateException("读取到加密的动态配置，但未配置 config.encryptionKey");
    }
    try {
      byte[] combined = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
      if (combined.length <= IV_LENGTH) {
        throw new IllegalArgumentException("密文长度非法");
      }
      byte[] iv = new byte[IV_LENGTH];
      byte[] ciphertext = new byte[combined.length - IV_LENGTH];
      System.arraycopy(combined, 0, iv, 0, IV_LENGTH);
      System.arraycopy(combined, IV_LENGTH, ciphertext, 0, ciphertext.length);
      Cipher cipher = Cipher.getInstance(TRANSFORMATION);
      cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
      return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
    } catch (Exception e) {
      throw new IllegalStateException("动态配置敏感字段解密失败（请检查 config.encryptionKey 是否匹配）", e);
    }
  }

  private static SecretKey deriveKey(String masterSecret) {
    try {
      MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
      byte[] hash = sha256.digest(masterSecret.getBytes(StandardCharsets.UTF_8));
      return new SecretKeySpec(hash, "AES");
    } catch (Exception e) {
      throw new IllegalStateException("初始化配置加密密钥失败", e);
    }
  }
}

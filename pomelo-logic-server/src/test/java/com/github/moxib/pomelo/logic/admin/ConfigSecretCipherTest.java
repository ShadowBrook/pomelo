package com.github.moxib.pomelo.logic.admin;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigSecretCipherTest {

  @Test
  void encryptAndDecryptRoundTrip() {
    ConfigSecretCipher cipher = new ConfigSecretCipher("prod-master-secret-2026");
    assertTrue(cipher.enabled());

    String encrypted = cipher.encrypt("sk-live-secret-token");
    assertTrue(encrypted.startsWith(ConfigSecretCipher.PREFIX));
    assertNotEquals("sk-live-secret-token", encrypted);
    assertEquals("sk-live-secret-token", cipher.decrypt(encrypted));
    // 幂等：已是密文不重复加密
    assertEquals(encrypted, cipher.encrypt(encrypted));
    // 兼容历史明文
    assertEquals("legacy-plain", cipher.decrypt("legacy-plain"));
  }

  @Test
  void withoutKeyLeavesPlaintextAndRejectsEncrypted() {
    ConfigSecretCipher noKey = new ConfigSecretCipher("");
    assertFalse(noKey.enabled());
    assertEquals("plain", noKey.encrypt("plain"));
    assertEquals("plain", noKey.decrypt("plain"));

    ConfigSecretCipher withKey = new ConfigSecretCipher("another-key");
    String enc = withKey.encrypt("secret");
    assertThrows(IllegalStateException.class, () -> noKey.decrypt(enc));
  }

  @Test
  void blocksCloudMetadataEndpoints() {
    assertTrue(DynamicConfigService.isBlockedMetadataEndpoint("http://169.254.169.254/latest/meta-data/"));
    assertTrue(DynamicConfigService.isBlockedMetadataEndpoint("http://metadata.google.internal/computeMetadata/v1/"));
    assertFalse(DynamicConfigService.isBlockedMetadataEndpoint("http://10.0.0.12:9000"));
    assertFalse(DynamicConfigService.isBlockedMetadataEndpoint("https://oss.example.com"));
  }
}

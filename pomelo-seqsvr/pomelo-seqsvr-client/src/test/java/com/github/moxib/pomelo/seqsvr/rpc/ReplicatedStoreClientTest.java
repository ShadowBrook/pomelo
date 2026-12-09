package com.github.moxib.pomelo.seqsvr.rpc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("多副本 StoreClient 仲裁配置")
class ReplicatedStoreClientTest {

  private static final List<String> THREE = List.of("s.r1", "s.r2", "s.r3");

  @Test
  @DisplayName("写读集合相交：3 副本 2 写 2 读通过")
  void validQuorum() {
    assertDoesNotThrow(() -> new ReplicatedStoreClient(null, THREE, 2, 2));
  }

  @Test
  @DisplayName("写读集合不相交：5 副本 2 写 2 读拒绝启动")
  void rejectsNonOverlappingQuorum() {
    List<String> five = List.of("s.r1", "s.r2", "s.r3", "s.r4", "s.r5");
    assertThrows(IllegalArgumentException.class,
      () -> new ReplicatedStoreClient(null, five, 2, 2));
  }

  @Test
  @DisplayName("仲裁数超过副本数或非正数：拒绝启动")
  void rejectsInvalidArbiters() {
    assertThrows(IllegalArgumentException.class,
      () -> new ReplicatedStoreClient(null, THREE, 4, 1));
    assertThrows(IllegalArgumentException.class,
      () -> new ReplicatedStoreClient(null, THREE, 0, 2));
  }
}

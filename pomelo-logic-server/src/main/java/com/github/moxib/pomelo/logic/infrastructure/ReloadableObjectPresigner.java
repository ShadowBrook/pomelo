package com.github.moxib.pomelo.logic.infrastructure;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 可热切换的对象存储预签名器代理。
 * <p>
 * 持有一个 {@link AtomicReference}，管理端更新 OSS 配置后通过 {@link #reload(ObjectPresigner)}
 * 原子替换为新的 {@link MinioObjectPresigner}，正在进行的签名调用无锁且互不干扰。
 */
public class ReloadableObjectPresigner implements ObjectPresigner {

  private final AtomicReference<ObjectPresigner> delegate;

  public ReloadableObjectPresigner(ObjectPresigner initial) {
    this.delegate = new AtomicReference<>(Objects.requireNonNull(initial, "initial presigner"));
  }

  public void reload(ObjectPresigner next) {
    delegate.set(Objects.requireNonNull(next, "next presigner"));
  }

  public ObjectPresigner current() {
    return delegate.get();
  }

  @Override
  public String presignPut(String objectKey, String contentType) {
    return delegate.get().presignPut(objectKey, contentType);
  }

  @Override
  public String presignGet(String objectKey) {
    return delegate.get().presignGet(objectKey);
  }
}

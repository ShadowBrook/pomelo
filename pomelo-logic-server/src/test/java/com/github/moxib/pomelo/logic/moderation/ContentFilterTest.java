package com.github.moxib.pomelo.logic.moderation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("敏感词 DFA 过滤器")
class ContentFilterTest {

  @Test
  @DisplayName("REJECT 模式大小写不敏感命中并拒绝")
  void rejectModeBlocksSensitiveWords() {
    ContentFilter filter = new ContentFilter(true, ContentFilter.Mode.REJECT, List.of("badword", "赌博"));
    ContentFilter.Result hit = filter.filter("hello BadWord world");
    assertTrue(hit.matched());
    assertTrue(hit.blocked());
    assertEquals("BadWord", hit.matchedWord());

    ContentFilter.Result hitCn = filter.filter("不要参与赌博活动");
    assertTrue(hitCn.blocked());
    assertEquals("赌博", hitCn.matchedWord());

    ContentFilter.Result ok = filter.filter("正常聊天内容");
    assertFalse(ok.matched());
    assertFalse(ok.blocked());
  }

  @Test
  @DisplayName("MASK 模式按最长匹配替换为星号且支持热重载")
  void maskModeAndReload() {
    ContentFilter filter = new ContentFilter(true, ContentFilter.Mode.MASK, List.of("spam", "spammer"));
    ContentFilter.Result res = filter.filter("hi SPAMMER and spam!");
    assertTrue(res.matched());
    assertFalse(res.blocked());
    assertEquals("hi ******* and ****!", res.output());

    filter.reload(List.of("newbad"));
    assertFalse(filter.filter("spam").matched());
    assertEquals("******", filter.filter("newbad").output());
  }

  @Test
  @DisplayName("禁用时直接放行")
  void disabledPassesAll() {
    ContentFilter filter = ContentFilter.disabled();
    ContentFilter.Result res = filter.filter("anything");
    assertFalse(res.matched());
    assertFalse(res.blocked());
    assertEquals("anything", res.output());
  }
}

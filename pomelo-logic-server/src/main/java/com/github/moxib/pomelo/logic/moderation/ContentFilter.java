package com.github.moxib.pomelo.logic.moderation;

import com.github.moxib.pomelo.config.ConfigHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 基于 DFA（Trie 前缀树）的轻量敏感词过滤器。
 * 匹配不区分大小写，支持 {@link Mode#REJECT}（拒绝发送）与 {@link Mode#MASK}（替换为 {@code *}）两种策略，
 * 通过不可变根快照引用支持运行期无锁热重载。
 */
public final class ContentFilter {

  private static final Logger LOG = LoggerFactory.getLogger(ContentFilter.class);

  public enum Mode {
    REJECT,
    MASK;

    public static Mode parse(String raw) {
      if (raw != null && "mask".equalsIgnoreCase(raw.trim())) {
        return MASK;
      }
      return REJECT;
    }
  }

  public record Result(boolean matched, boolean blocked, String matchedWord, String output) {
    public static Result pass(String text) {
      return new Result(false, false, null, text);
    }
  }

  private static final class Node {
    final Map<Character, Node> next = new HashMap<>();
    boolean end;
  }

  private final boolean enabled;
  private final Mode mode;
  private volatile Node root;
  private volatile int wordCount;

  public ContentFilter(boolean enabled, Mode mode, Collection<String> words) {
    this.enabled = enabled;
    this.mode = mode == null ? Mode.REJECT : mode;
    reload(words);
  }

  public static ContentFilter disabled() {
    return new ContentFilter(false, Mode.REJECT, List.of());
  }

  public static ContentFilter fromConfig() {
    boolean enabled = ConfigHolder.getBoolean("moderation.enabled", false);
    Mode mode = Mode.parse(ConfigHolder.getString("moderation.mode", "REJECT"));
    List<String> words = new ArrayList<>();
    String inline = ConfigHolder.getString("moderation.words", "");
    if (inline != null && !inline.isBlank()) {
      for (String part : inline.split(",")) {
        String trimmed = part.trim();
        if (!trimmed.isEmpty()) {
          words.add(trimmed);
        }
      }
    }
    String file = ConfigHolder.getString("moderation.wordsFile", "");
    if (file != null && !file.isBlank()) {
      Path path = Path.of(file.trim());
      if (Files.isRegularFile(path)) {
        try {
          for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
              words.add(trimmed);
            }
          }
        } catch (IOException e) {
          LOG.warn("读取敏感词库文件失败 path={}: {}", file, e.getMessage());
        }
      } else {
        LOG.warn("敏感词库文件不存在: {}", file);
      }
    }
    ContentFilter filter = new ContentFilter(enabled, mode, words);
    if (enabled) {
      LOG.info("敏感词过滤已启用: mode={} words={}", mode, filter.wordCount);
    }
    return filter;
  }

  /** 热更新词库（原子替换 Trie 根节点） */
  public void reload(Collection<String> words) {
    Node fresh = new Node();
    int count = 0;
    if (words != null) {
      for (String raw : words) {
        if (raw == null || raw.isBlank()) {
          continue;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        Node cur = fresh;
        for (int i = 0; i < normalized.length(); i++) {
          cur = cur.next.computeIfAbsent(normalized.charAt(i), k -> new Node());
        }
        if (!cur.end) {
          cur.end = true;
          count++;
        }
      }
    }
    this.root = fresh;
    this.wordCount = count;
  }

  public boolean isEnabled() {
    return enabled;
  }

  public Result filter(String text) {
    if (!enabled || wordCount == 0 || text == null || text.isEmpty()) {
      return Result.pass(text);
    }
    Node currentRoot = this.root;
    String lower = text.toLowerCase(Locale.ROOT);
    int len = lower.length();
    char[] masked = null;
    String firstWord = null;
    int i = 0;
    while (i < len) {
      int matchEnd = longestMatchEnd(currentRoot, lower, i);
      if (matchEnd > i) {
        String word = text.substring(i, matchEnd);
        if (firstWord == null) {
          firstWord = word;
        }
        if (mode == Mode.REJECT) {
          return new Result(true, true, firstWord, text);
        }
        if (masked == null) {
          masked = text.toCharArray();
        }
        for (int j = i; j < matchEnd; j++) {
          masked[j] = '*';
        }
        i = matchEnd;
      } else {
        i++;
      }
    }
    if (firstWord == null) {
      return Result.pass(text);
    }
    return new Result(true, false, firstWord, new String(masked));
  }

  private static int longestMatchEnd(Node root, String text, int start) {
    Node cur = root;
    int lastEnd = start;
    for (int i = start; i < text.length(); i++) {
      cur = cur.next.get(text.charAt(i));
      if (cur == null) {
        break;
      }
      if (cur.end) {
        lastEnd = i + 1;
      }
    }
    return lastEnd;
  }
}

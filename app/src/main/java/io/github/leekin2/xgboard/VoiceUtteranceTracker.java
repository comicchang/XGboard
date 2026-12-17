package io.github.leekin2.xgboard;

import java.util.Locale;

/**
 * 纯 Java 语音段落提取与就地替换校验器（零 Android 依赖）。
 *
 * <p>仅在停麦稳定后比对开麦前与停麦后的光标前文本，提取本次新增整段口语；
 * 异步整理返回后再次校验光标前文本未被用户手改，防止误覆盖。
 */
public final class VoiceUtteranceTracker {

    private static final int MAX_EXPANSION_FACTOR = 4;
    private static final int MAX_EXPANSION_SLACK = 80;
    private static final int MIN_OVERLAP_ANCHOR = 12;

    private VoiceUtteranceTracker() { }

    public static final class UtteranceSnapshot {
        public final String expectedBeforeCursor;
        public final String utterance;
        public final int deleteCount;

        public UtteranceSnapshot(String expectedBeforeCursor, String utterance, int deleteCount) {
            this.expectedBeforeCursor = expectedBeforeCursor;
            this.utterance = utterance;
            this.deleteCount = deleteCount;
        }
    }

    public static UtteranceSnapshot extractUtterance(
            String baselineBefore,
            String currentBefore,
            int minChars,
            int maxChars) {
        if (currentBefore == null || currentBefore.isEmpty()) {
            return null;
        }
        String base = baselineBefore == null ? "" : baselineBefore;
        String delta = computeDelta(base, currentBefore);
        if (delta == null || delta.isEmpty()) {
            return null;
        }
        String trimmed = delta.trim();
        if (trimmed.length() < minChars || delta.length() > maxChars) {
            return null;
        }
        return new UtteranceSnapshot(currentBefore, delta, delta.length());
    }

    private static String computeDelta(String base, String cur) {
        if (base.isEmpty()) {
            return cur;
        }
        if (cur.startsWith(base)) {
            return cur.substring(base.length());
        }
        int maxTrim = Math.min(3, base.length());
        for (int trim = 1; trim <= maxTrim; trim++) {
            String prefix = base.substring(0, base.length() - trim);
            if (!prefix.isEmpty() && cur.startsWith(prefix) && cur.length() > prefix.length()) {
                return cur.substring(prefix.length());
            }
        }
        if (base.length() >= 3000) {
            int maxAnchor = Math.min(base.length(), cur.length());
            for (int len = maxAnchor; len >= MIN_OVERLAP_ANCHOR; len--) {
                String tail = base.substring(base.length() - len);
                if (cur.startsWith(tail)) {
                    return cur.substring(len);
                }
            }
        }
        return null;
    }

    public static String cleanModelOutput(String raw) {
        if (raw == null) return "";
        String s = raw;
        while (true) {
            String lower = s.toLowerCase(Locale.US);
            int open = lower.indexOf("<think>");
            if (open < 0) break;
            int close = lower.indexOf("</think>", open + 7);
            if (close < 0) {
                s = s.substring(0, open);
                break;
            }
            s = s.substring(0, open) + s.substring(close + 8);
        }
        s = s.trim();
        if (s.startsWith("```") && s.endsWith("```") && s.length() >= 6) {
            int nl = s.indexOf('\n');
            if (nl > 0 && nl < s.length() - 3) {
                s = s.substring(nl + 1, s.length() - 3).trim();
            }
        }
        return s;
    }

    public static boolean canSafelyReplace(
            String nowBeforeCursor,
            UtteranceSnapshot snap,
            String cleanedOutput) {
        if (nowBeforeCursor == null || snap == null || cleanedOutput == null) {
            return false;
        }
        if (cleanedOutput.trim().isEmpty()) {
            return false;
        }
        if (cleanedOutput.equals(snap.utterance) || cleanedOutput.trim().equals(snap.utterance.trim())) {
            return false;
        }
        int maxAllowed = Math.max(snap.utterance.length() * MAX_EXPANSION_FACTOR + MAX_EXPANSION_SLACK, 4000);
        if (cleanedOutput.length() > maxAllowed) {
            return false;
        }
        return nowBeforeCursor.equals(snap.expectedBeforeCursor)
                && nowBeforeCursor.endsWith(snap.utterance)
                && snap.deleteCount == snap.utterance.length();
    }
}

package io.github.leekin2.xgboard;

/**
 * Chinese Pinyin + digit rewrite decision (pure function, JVM-testable).
 *
 * Typing pinyin letters and then a digit makes Gboard commit the first candidate plus the
 * digits ("x" + "256" yields "汉256"). This class rewrites such a commit back to the raw
 * letters plus the digits ("x256"). The trailing digit run may also be empty to cover engines
 * that commit the candidate and the digits separately ("汉" then "256").
 *
 * Callers must gate on a real digit key press (see GboardExtras.noteDigitTrigger): candidate
 * taps, space/Enter confirmations and English input never set that trigger, so they are never
 * rewritten. Shape guards here (all must pass to rewrite):
 * 1. The raw pinyin is non-empty, pure ASCII letters;
 * 2. The commit is non-empty and differs from the raw pinyin;
 * 3. The commit head (before an optional trailing digit run) is non-empty and not the raw text;
 * 4. The head is pure CJK ideographs — English candidates, punctuation and mixed faces pass.
 */
public final class PinyinDigitRewrite {

    private PinyinDigitRewrite() {
    }

    /**
     * @param commitText text Gboard is about to commit (or set as composing)
     * @param rawPinyin  the uncommitted raw pinyin letters, null when none
     * @return rewritten text; null when no rewrite applies
     */
    public static String rewrite(String commitText, String rawPinyin) {
        if (commitText == null || commitText.isEmpty()) {
            return null;
        }
        if (rawPinyin == null || rawPinyin.isEmpty()) {
            return null;
        }
        if (commitText.equals(rawPinyin)) {
            return null;
        }
        if (!isLatinLetters(rawPinyin)) {
            return null;
        }
        int cut = commitText.length();
        while (cut > 0 && isDigit(commitText.charAt(cut - 1))) {
            cut--;
        }
        String head = commitText.substring(0, cut);
        if (head.isEmpty() || head.equalsIgnoreCase(rawPinyin)) {
            return null;
        }
        if (!isCjkIdeographs(head)) {
            return null;
        }
        return rawPinyin + commitText.substring(cut);
    }

    /** Half-width 0-9 and full-width ０-９ (full-width mode digits trigger the same rewrite). */
    static boolean isDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= '０' && c <= '９');
    }

    static boolean isLatinLetters(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) {
                return false;
            }
        }
        return true;
    }

    /** CJK Unified Ideographs (incl. Extension A) only — punctuation/letter/digit faces excluded. */
    static boolean isCjkIdeographs(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '一' && c <= '鿿') || (c >= '㐀' && c <= '䶿'))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 追踪当前组字轮次键入的原始 ASCII 字母。
     * 若中途停顿超过 10 秒、长度超过 32 或遇到非字母字符导致缓冲不完整，则标记为失效直至 clear()，
     * 由调用方直接跳过改写/上屏，避免只提交残缺片段。
     */
    static final class RawLetterBuffer {
        static final long PAUSE_LIMIT_MS = 10_000L;
        static final int MAX_LEN = 32;

        private final StringBuilder buf = new StringBuilder();
        private long updatedAtMs;
        private boolean incomplete;

        synchronized void append(char c, long nowMs) {
            if (incomplete) {
                updatedAtMs = nowMs;
                return;
            }
            if (buf.length() > 0 && nowMs - updatedAtMs > PAUSE_LIMIT_MS) {
                buf.setLength(0);
                incomplete = true;
                updatedAtMs = nowMs;
                return;
            }
            if (buf.length() >= MAX_LEN) {
                buf.setLength(0);
                incomplete = true;
                updatedAtMs = nowMs;
                return;
            }
            buf.append(c);
            updatedAtMs = nowMs;
        }

        synchronized void pop(long nowMs) {
            if (incomplete) {
                updatedAtMs = nowMs;
                return;
            }
            if (buf.length() > 0 && nowMs - updatedAtMs > PAUSE_LIMIT_MS) {
                buf.setLength(0);
                incomplete = true;
                updatedAtMs = nowMs;
                return;
            }
            if (buf.length() > 0) {
                buf.setLength(buf.length() - 1);
                updatedAtMs = nowMs;
            }
        }

        synchronized void invalidate() {
            buf.setLength(0);
            incomplete = true;
        }

        synchronized String snapshot(long nowMs) {
            if (incomplete || buf.length() == 0) {
                return null;
            }
            if (nowMs - updatedAtMs > PAUSE_LIMIT_MS) {
                buf.setLength(0);
                incomplete = true;
                return null;
            }
            return buf.toString();
        }

        synchronized void clear() {
            buf.setLength(0);
            incomplete = false;
            updatedAtMs = 0L;
        }
    }
}

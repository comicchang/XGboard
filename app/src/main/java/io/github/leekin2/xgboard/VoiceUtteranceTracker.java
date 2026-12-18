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
    private static final int MIN_OVERLAP_ANCHOR = 64;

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
        if (baselineBefore == null || currentBefore == null || currentBefore.isEmpty()) {
            return null;
        }
        String delta = computeDelta(baselineBefore, currentBefore);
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
        if (base.length() >= 3000 && cur.length() == base.length()) {
            // 仅在满窗左移（base/cur 同为满窗且至少半窗连续重叠）时提取最小尾部增量，
            // 防止短锚点或非满窗文档误将已有正文当作新增语音删除。
            int minAnchor = Math.max(MIN_OVERLAP_ANCHOR, base.length() / 2);
            for (int len = base.length() - 1; len >= minAnchor; len--) {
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
                // 未闭合 <think> 表示模型输出异常截断，整体判无效返回空串交由上层回落原文
                return "";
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

    /**
     * 合并流式 ASR 多段定稿（final）与尾部未定稿（interim）文本，避免重复拼接与纠错重叠。
     */
    public static String mergeAsrTranscript(String committedFinals, String latestInterim) {
        String fin = committedFinals == null ? "" : committedFinals.trim();
        String mid = latestInterim == null ? "" : latestInterim.trim();
        if (fin.isEmpty()) return mid;
        if (mid.isEmpty()) return fin;
        if (fin.endsWith(mid) || fin.startsWith(mid)) return fin;
        if (mid.startsWith(fin)) return mid;
        // 识别流末段修正（如 fin="今天开会" / mid="今天在开会"）：若共享长前缀且新片段更完整，替换尾部重叠段
        int commonPrefix = 0;
        int minLen = Math.min(fin.length(), mid.length());
        while (commonPrefix < minLen && fin.charAt(commonPrefix) == mid.charAt(commonPrefix)) {
            commonPrefix++;
        }
        if (commonPrefix >= 2 && commonPrefix * 2 >= fin.length() && mid.length() >= fin.length()) {
            return mid;
        }
        // 处理尾部与头部局部重叠（如 fin="明天下午" / mid="下午两点"）
        int maxOverlap = Math.min(fin.length(), mid.length());
        for (int k = maxOverlap; k >= 2; k--) {
            if (fin.regionMatches(fin.length() - k, mid, 0, k)) {
                return fin + mid.substring(k);
            }
        }
        return joinSegment(fin, mid);
    }

    /**
     * 将已定稿的前序段落 {@code committedFinals} 与新到达的后续段 {@code nextPart} 顺序拼接。
     *
     * <p>与 {@link #mergeAsrTranscript} 不同，本方法绝不用 {@code commonPrefix} 覆写或吞掉已定稿前段，
     * 防止长停顿切分多个 segment 时，后续新句恰好共享前段开头字词而把前段冲掉：
     * <ul>
     *   <li>仅当 {@code nextPart} 完整以 {@code committedFinals} 开头时视为全量累积去重；</li>
     *   <li>若 {@code insertPausePunct} 为真且前段末尾与后段开头均无标点（中文场景），自动补 {@code ，} 保留停顿断句线索。</li>
     * </ul>
     */
    public static String appendAsrSegment(
            String committedFinals, String nextPart, boolean insertPausePunct) {
        String fin = committedFinals == null ? "" : committedFinals.trim();
        String next = nextPart == null ? "" : nextPart.trim();
        if (fin.isEmpty()) return next;
        if (next.isEmpty()) return fin;
        if (next.startsWith(fin)) return next;
        if (insertPausePunct && needsCjkPauseComma(fin, next)) {
            return fin + "，" + next;
        }
        return joinSegment(fin, next);
    }

    private static boolean needsCjkPauseComma(String left, String right) {
        if (left.isEmpty() || right.isEmpty()) return false;
        char lc = left.charAt(left.length() - 1);
        char rc = right.charAt(0);
        if (isSentencePunct(lc) || isSentencePunct(rc)
                || isOpeningPunct(lc) || isClosingOrAttachPunct(lc)
                || isClosingOrAttachPunct(rc)) {
            return false;
        }
        return isCjkIdeograph(lc) || isCjkIdeograph(rc);
    }

    private static boolean isSentencePunct(char c) {
        return c == '，' || c == '。' || c == '？' || c == '！' || c == '；' || c == '：' || c == '、'
                || c == ',' || c == '.' || c == '?' || c == '!' || c == ';' || c == ':';
    }

    private static boolean isCjkIdeograph(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF);
    }

    /**
     * 提交 Rambler 全量草稿（INTENT_EDIT_HISTORY）前校验光标前文本未被用户在整理期间改写（如快打逗号/退格/移动光标）。
     * 仅在发生 {@code windowSize} 长度截断窗口时允许后缀匹配，其余场景严格要求相等。
     */
    public static boolean isSurroundingStillIntact(
            String snapshotBeforeCursor, String liveBeforeCursor, int windowSize) {
        if (snapshotBeforeCursor == null || liveBeforeCursor == null) {
            return false;
        }
        if (liveBeforeCursor.equals(snapshotBeforeCursor)) {
            return true;
        }
        return windowSize > 0
                && snapshotBeforeCursor.length() >= windowSize
                && liveBeforeCursor.length() == windowSize
                && snapshotBeforeCursor.endsWith(liveBeforeCursor);
    }

    /**
     * 校验停麦至整理完成期间，光标后文本是否保持未变（与 {@link #isSurroundingStillIntact} 对称，
     * 仅允许因 {@code getTextAfterCursor(windowSize)} 右截窗导致的前缀对齐）。
     */
    public static boolean isAfterCursorStillIntact(
            String snapshotAfterCursor, String liveAfterCursor, int windowSize) {
        if (snapshotAfterCursor == null || liveAfterCursor == null) {
            return false;
        }
        if (liveAfterCursor.equals(snapshotAfterCursor)) {
            return true;
        }
        return windowSize > 0
                && snapshotAfterCursor.length() >= windowSize
                && liveAfterCursor.length() == windowSize
                && snapshotAfterCursor.startsWith(liveAfterCursor);
    }

    /**
     * 当原本可走 fullDraft 路径但整理期间光标上下文发生轻微变化（如停麦后快打逗号）时，
     * 判定能否安全降级为当前光标处 {@code commitText}：
     * <ol>
     *   <li>当前必须无选区（防止覆盖用户新选中的正文）；</li>
     *   <li>光标后文仍与快照一致（防止光标移到前文某处错位插入）；</li>
     *   <li>光标前文必须与快照一致或仅在末尾纯追加字符（如快打逗号/空格）。</li>
     * </ol>
     */
    public static boolean canSafelyDirectCommitAfterDrift(
            String snapshotBefore,
            String snapshotAfter,
            String liveBefore,
            String liveAfter,
            CharSequence liveSelected,
            int beforeWin,
            int afterWin) {
        if (liveSelected != null && liveSelected.length() > 0) {
            return false;
        }
        if (snapshotBefore == null || snapshotAfter == null || liveBefore == null || liveAfter == null) {
            return false;
        }
        if (!isAfterCursorStillIntact(snapshotAfter, liveAfter, afterWin)) {
            return false;
        }
        if (isSurroundingStillIntact(snapshotBefore, liveBefore, beforeWin)) {
            return true;
        }
        // 仅允许非空基线在原光标末尾纯追加 <=8 个字符（如停麦后快打逗号/句号/空格），
        // 严禁空基线恒真或用户已继续输入长段新文字后仍错位直插。
        if (!snapshotBefore.isEmpty()
                && liveBefore.length() > snapshotBefore.length()
                && (liveBefore.length() - snapshotBefore.length()) <= 8
                && liveBefore.startsWith(snapshotBefore)) {
            return true;
        }
        if (beforeWin > 0 && snapshotBefore.length() >= beforeWin && liveBefore.length() == beforeWin) {
            int minAnchor = Math.max(beforeWin - 8, MIN_OVERLAP_ANCHOR);
            for (int len = beforeWin - 1; len >= minAnchor; len--) {
                String tail = snapshotBefore.substring(snapshotBefore.length() - len);
                if (liveBefore.startsWith(tail)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 判定 {@code directCommitOnly} 会话在提交时刻能否安全 {@code commitText}：
     * 1. 必须拥有可验证的前后文快照且当前光标前后文未漂移（防止改选另一处同文本或移动光标后错位插入）；
     * 2. 开麦时有选区则当前必须仍精确选中同一文本；开麦时无选区则当前必须无选区。
     */
    public static boolean canSafelyDirectCommitWhenDirectOnly(
            boolean hasVerifiableContext,
            String snapshotBefore,
            String snapshotAfter,
            String liveBefore,
            String liveAfter,
            int beforeWin,
            int afterWin,
            boolean hasInitialSelection,
            String initialSelectedText,
            CharSequence liveSelected) {
        if (!hasVerifiableContext) {
            return false;
        }
        if (!isSurroundingStillIntact(snapshotBefore, liveBefore, beforeWin)
                || !isAfterCursorStillIntact(snapshotAfter, liveAfter, afterWin)) {
            return false;
        }
        boolean hasLiveSel = liveSelected != null && liveSelected.length() > 0;
        if (hasInitialSelection) {
            if (!hasLiveSel) {
                return false;
            }
            String initSel = initialSelectedText == null ? "" : initialSelectedText;
            return !initSel.isEmpty() && initSel.equals(liveSelected.toString());
        }
        return !hasLiveSel;
    }

    /**
     * 实时候选预览上屏后的输入框锚点匹配结果：
     * <ul>
     *   <li>{@link Kind#INTACT}：光标前严格等于 {@code snapshotBefore + lastPreview}（含满窗后缀对齐）；</li>
     *   <li>{@link Kind#TRAILING_TYPED}：用户在润色等待期于候选末尾顺手追加了少量标点/空白（{@code <=8} 字符）；</li>
     *   <li>{@link Kind#DRIFTED}：用户删改了候选文本或移动了光标，禁止强行替换以免破坏用户输入。</li>
     * </ul>
     */
    public static final class PreviewMatch {
        public enum Kind { INTACT, TRAILING_TYPED, DRIFTED }

        public final Kind kind;
        public final String trailingTyped;

        private PreviewMatch(Kind kind, String trailingTyped) {
            this.kind = kind;
            this.trailingTyped = trailingTyped == null ? "" : trailingTyped;
        }

        static PreviewMatch intact() {
            return new PreviewMatch(Kind.INTACT, "");
        }

        static PreviewMatch trailing(String trailingTyped) {
            return new PreviewMatch(Kind.TRAILING_TYPED, trailingTyped);
        }

        static PreviewMatch drifted() {
            return new PreviewMatch(Kind.DRIFTED, "");
        }
    }

    public static PreviewMatch matchLivePreviewState(
            String snapshotBefore,
            String lastPreview,
            String liveBefore,
            int beforeWin) {
        if (snapshotBefore == null || lastPreview == null || lastPreview.isEmpty() || liveBefore == null) {
            return PreviewMatch.drifted();
        }
        String expected = snapshotBefore + lastPreview;
        if (isSurroundingStillIntact(expected, liveBefore, beforeWin)) {
            return PreviewMatch.intact();
        }
        // 检测润色等待期间用户在候选末尾顺手敲入 <=8 个字符（如快打逗号/句号/空格）
        int maxTrail = Math.min(8, liveBefore.length() - lastPreview.length());
        for (int trailLen = 1; trailLen <= maxTrail; trailLen++) {
            String prefix = liveBefore.substring(0, liveBefore.length() - trailLen);
            if (!prefix.endsWith(lastPreview)) continue;
            String beforePreview = prefix.substring(0, prefix.length() - lastPreview.length());
            int effectiveWin = beforeWin > 0 ? Math.max(0, beforeWin - lastPreview.length() - trailLen) : 0;
            if (beforePreview.equals(snapshotBefore)
                    || (beforeWin > 0
                    && liveBefore.length() == beforeWin
                    && effectiveWin >= MIN_OVERLAP_ANCHOR
                    && snapshotBefore.length() >= effectiveWin
                    && snapshotBefore.endsWith(beforePreview))) {
                return PreviewMatch.trailing(liveBefore.substring(liveBefore.length() - trailLen));
            }
        }
        return PreviewMatch.drifted();
    }

    /**
     * 仿 Gboard {@code JetsonLiteHandler.g(Loxs, String)} 将整理后的新文本与光标前后上下文拼回完整草稿，
     * 同时对中文/全角标点与 ASCII 标点边界避免强插多余空格，供 {@code AgenticDictationTextEditor} 原生 diff 上屏与撤销。
     */
    public static String stitchSurroundingText(String beforeCursor, String afterCursor, String dictated) {
        String before = beforeCursor == null ? "" : beforeCursor;
        String after = afterCursor == null ? "" : afterCursor;
        String mid = dictated == null ? "" : dictated;
        if (before.isEmpty() && after.isEmpty()) {
            return mid;
        }
        String leftJoined = joinSegment(before, mid);
        return joinSegment(leftJoined, after);
    }

    private static String joinSegment(String left, String right) {
        if (left == null || left.isEmpty()) return right == null ? "" : right;
        if (right == null || right.isEmpty()) return left;
        char lc = left.charAt(left.length() - 1);
        char rc = right.charAt(0);
        if (Character.isWhitespace(lc) || Character.isWhitespace(rc)
                || isNoSpaceBoundary(lc) || isNoSpaceBoundary(rc)
                || isOpeningPunct(lc) || isClosingOrAttachPunct(rc)) {
            return left + right;
        }
        return left + ' ' + right;
    }

    private static boolean isOpeningPunct(char c) {
        return c == '(' || c == '[' || c == '{' || c == '"' || c == '\'' || c == '/' || c == '-';
    }

    private static boolean isClosingOrAttachPunct(char c) {
        return c == ',' || c == '.' || c == '!' || c == '?' || c == ';' || c == ':'
                || c == ')' || c == ']' || c == '}' || c == '%';
    }

    private static boolean isNoSpaceBoundary(char c) {
        if (c >= 0x4E00 && c <= 0x9FFF) return true;
        if (c >= 0x3400 && c <= 0x4DBF) return true;
        if (c >= 0x3000 && c <= 0x303F) return true;
        if (c >= 0xFF00 && c <= 0xFFEF) return true;
        return false;
    }
}

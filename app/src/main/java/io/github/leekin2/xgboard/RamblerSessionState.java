package io.github.leekin2.xgboard;

/**
 * 纯 Java Rambler 替换会话状态机（零 Android 依赖，便于单测验证全部竞态与故障路径）。
 *
 * <p>核心不变量（全部在同一把对象锁内维护）：
 * <ol>
 *   <li>一旦 {@code cancelled} 或 {@code stopDelivered} 为真，绝不再调用 {@code cbOnTranscription (j)}
 *       （数学上杜绝 {@code i -> j} 乱序或取消后误上屏）；</li>
 *   <li>每条终态路径（正常提交、空文本、错误无转写、错误抢救、取消、超时）保证
 *       {@code cbOnStopRecognition (i)} 恰好送达一次；</li>
 *   <li>同一逻辑会话的网络重试（{@code retryBatch}）复用已有 {@code finalChunks}，不清空前文。</li>
 * </ol>
 */
final class RamblerSessionState {

    final int id;
    final String editorKey;
    final String beforeCursor;
    final String afterCursor;
    /** true 表示开麦上下文不可读或存在选区，禁止走 INTENT_EDIT_HISTORY 全文替换，改走安全光标直插。 */
    final boolean directCommitOnly;
    final boolean hasVerifiableContext;
    final boolean hasInitialSelection;
    final String initialSelectedText;

    private Object realCb;
    private Object boundRecognizer;
    private int attemptSeq = 1;
    private final StringBuilder finalChunks = new StringBuilder();
    private String latestInterim = "";
    private Object lastRawAaks;

    private boolean finishDispatched;
    private boolean stopDelivered;
    private boolean transcriptionDelivered;
    private boolean cancelled;
    private boolean nativeFallback;
    private boolean erroredNoTranscript;
    private boolean previewShown;
    private String lastPreviewText = "";

    RamblerSessionState(
            int id,
            String editorKey,
            Object realCb,
            String beforeCursor,
            String afterCursor) {
        this(id, editorKey, realCb, beforeCursor, afterCursor, false);
    }

    RamblerSessionState(
            int id,
            String editorKey,
            Object realCb,
            String beforeCursor,
            String afterCursor,
            boolean directCommitOnly) {
        this(id, editorKey, realCb, beforeCursor, afterCursor, directCommitOnly, true, false, "");
    }

    RamblerSessionState(
            int id,
            String editorKey,
            Object realCb,
            String beforeCursor,
            String afterCursor,
            boolean directCommitOnly,
            boolean hasVerifiableContext,
            boolean hasInitialSelection,
            String initialSelectedText) {
        this.id = id;
        this.editorKey = editorKey == null ? "" : editorKey;
        this.realCb = realCb;
        this.beforeCursor = beforeCursor == null ? "" : beforeCursor;
        this.afterCursor = afterCursor == null ? "" : afterCursor;
        this.directCommitOnly = directCommitOnly;
        this.hasVerifiableContext = hasVerifiableContext;
        this.hasInitialSelection = hasInitialSelection;
        this.initialSelectedText = initialSelectedText == null ? "" : initialSelectedText;
    }

    synchronized Object getRealCb() {
        return realCb;
    }

    synchronized int getAttemptSeq() {
        return attemptSeq;
    }

    synchronized boolean isCurrentAttempt(int attempt) {
        return this.attemptSeq == attempt;
    }

    synchronized void bindRecognizer(Object recognizer) {
        if (recognizer != null) {
            this.boundRecognizer = recognizer;
        }
    }

    synchronized boolean matchesRecognizer(Object recognizer) {
        return recognizer != null && this.boundRecognizer == recognizer;
    }

    synchronized Object getLastRawAaks() {
        return lastRawAaks;
    }

    synchronized boolean isCancelled() {
        return cancelled;
    }

    synchronized boolean isFinishDispatched() {
        return finishDispatched;
    }

    synchronized boolean isStopDelivered() {
        return stopDelivered;
    }

    synchronized boolean isNativeFallback() {
        return nativeFallback;
    }

    synchronized boolean isErroredNoTranscript() {
        return erroredNoTranscript;
    }

    synchronized boolean isTranscriptionDelivered() {
        return transcriptionDelivered;
    }

    synchronized boolean hasPreviewShown() {
        return previewShown;
    }

    synchronized String getLastPreviewText() {
        return lastPreviewText;
    }

    /** 记录说话期间已通过 setComposingText 展示在光标处的实时候选文本。 */
    synchronized void markPreviewShown(String text) {
        if (text != null && !text.isEmpty()) {
            this.previewShown = true;
            this.lastPreviewText = text;
        }
    }

    synchronized void clearPreviewState() {
        this.previewShown = false;
        this.lastPreviewText = "";
    }

    synchronized void markNativeFallback() {
        nativeFallback = true;
    }

    synchronized void markErroredNoTranscript() {
        erroredNoTranscript = true;
    }

    /** 同一会话网络重试时附着新回调，保留已累积的定稿文本；若上下文已变化则拒绝附着以新建会话。 */
    synchronized boolean tryAttachRetry(
            Object newRealCb,
            String curEditorKey,
            String curBeforeCursor,
            String curAfterCursor,
            boolean curDirectOnly) {
        if (cancelled || stopDelivered || finishDispatched || nativeFallback || erroredNoTranscript) {
            return false;
        }
        String ed = curEditorKey == null ? "" : curEditorKey;
        if (!editorKey.equals(ed)) return false;
        if (directCommitOnly != curDirectOnly) return false;
        if (!directCommitOnly) {
            String bc = curBeforeCursor == null ? "" : curBeforeCursor;
            String ac = curAfterCursor == null ? "" : curAfterCursor;
            if (!beforeCursor.equals(bc) || !afterCursor.equals(ac)) return false;
        }
        if (newRealCb != null) {
            this.realCb = newRealCb;
        }
        this.attemptSeq++;
        return true;
    }

    synchronized void onAsrSegments(String finalPart, String interimPart, Object rawAaks) {
        if (cancelled || finishDispatched || stopDelivered || nativeFallback || erroredNoTranscript) return;
        boolean hasFinal = finalPart != null && !finalPart.isEmpty();
        boolean hasInterim = interimPart != null && !interimPart.isEmpty();
        if (hasFinal) {
            // 已定稿段落严格顺序累积，绝不因前两字巧合撞前缀而冲掉前序停顿段
            String merged = VoiceUtteranceTracker.appendAsrSegment(
                    finalChunks.toString(), finalPart, true);
            finalChunks.setLength(0);
            finalChunks.append(merged);
            latestInterim = "";
            if (rawAaks != null) {
                lastRawAaks = rawAaks;
            }
        }
        if (hasInterim) {
            latestInterim = interimPart;
            if (lastRawAaks == null && rawAaks != null) {
                lastRawAaks = rawAaks;
            }
        }
    }

    synchronized String buildRawTranscript() {
        return VoiceUtteranceTracker.appendAsrSegment(finalChunks.toString(), latestInterim, true);
    }

    synchronized boolean hasTranscript() {
        return !buildRawTranscript().isEmpty();
    }

    synchronized boolean tryClaimFinish() {
        if (cancelled || finishDispatched || stopDelivered || nativeFallback || erroredNoTranscript) {
            return false;
        }
        finishDispatched = true;
        return true;
    }

    /**
     * 原子取消会话：若尚未发送 {@code onStopRecognition} 则返回 {@code true} 通知调用方送达一次。
     */
    synchronized boolean cancelAndClaimStop() {
        cancelled = true;
        if (stopDelivered) return false;
        stopDelivered = true;
        return true;
    }

    /** 准备阶段未将 proxy 交给识别器前的静默取消：封死状态但不向 realCb 投递多余的 stop。 */
    synchronized void cancelSilently() {
        cancelled = true;
        stopDelivered = true;
    }

    /**
     * 原子提交终态转写并随后送达一次 {@code onStopRecognition}。
     * 锁内仅完成状态切换，释放锁后再调用外部回调，避免重入或锁反转阻塞 IME。
     */
    boolean commitAndStopAtomically(
            Runnable deliverTranscription, Runnable deliverStop) {
        synchronized (this) {
            if (cancelled || stopDelivered) {
                return false;
            }
            stopDelivered = true;
        }
        try {
            if (deliverTranscription != null) {
                deliverTranscription.run();
                synchronized (this) {
                    transcriptionDelivered = true;
                }
            }
        } finally {
            if (deliverStop != null) {
                deliverStop.run();
            }
        }
        return true;
    }

    /** 仅送达一次 {@code onStopRecognition}（不调用转写回调）。 */
    boolean deliverStopOnlyOnce(Runnable deliverStop) {
        synchronized (this) {
            if (stopDelivered) return false;
            stopDelivered = true;
        }
        if (deliverStop != null) {
            deliverStop.run();
        }
        return true;
    }
}

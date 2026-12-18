package io.github.leekin2.xgboard;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 语音润色测试对话框的文本历史栈（支持手动编辑、润色替换、撤销 Undo、重做 Redo 与重置）。
 */
public final class VoicePolishHistory {

    private static final int MAX_DEPTH = 32;

    private final Deque<String> undoStack = new ArrayDeque<>();
    private final Deque<String> redoStack = new ArrayDeque<>();
    private String current;
    private boolean manualDirty;

    public VoicePolishHistory(String initialText) {
        this.current = initialText == null ? "" : initialText;
    }

    public String getText() {
        return current;
    }

    public boolean canUndo() {
        return !undoStack.isEmpty();
    }

    public boolean canRedo() {
        return !redoStack.isEmpty();
    }

    public void onUserEdit(String newText) {
        String next = newText == null ? "" : newText;
        if (next.equals(current)) return;
        if (!manualDirty) {
            pushBounded(undoStack, current);
            manualDirty = true;
        }
        redoStack.clear();
        current = next;
    }

    public void applyPolish(String polishedText) {
        String next = polishedText == null ? "" : polishedText;
        if (next.equals(current)) return;
        pushBounded(undoStack, current);
        redoStack.clear();
        current = next;
        manualDirty = false;
    }

    public void resetToPreset(String presetText) {
        String next = presetText == null ? "" : presetText;
        if (next.equals(current)) return;
        pushBounded(undoStack, current);
        redoStack.clear();
        current = next;
        manualDirty = false;
    }

    public boolean undo() {
        if (undoStack.isEmpty()) return false;
        pushBounded(redoStack, current);
        current = undoStack.pop();
        manualDirty = false;
        return true;
    }

    public boolean redo() {
        if (redoStack.isEmpty()) return false;
        pushBounded(undoStack, current);
        current = redoStack.pop();
        manualDirty = false;
        return true;
    }

    private static void pushBounded(Deque<String> stack, String value) {
        stack.push(value);
        while (stack.size() > MAX_DEPTH) {
            stack.removeLast();
        }
    }
}

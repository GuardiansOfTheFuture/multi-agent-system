package com.paperai.service.recovery;

import java.util.List;

/** Only an ordered, contiguous prefix of this run may be reused. */
public final class StepReplay {
    public record Saved(int sequence, String role, String label, String output, long durationMs) {}
    private final List<Saved> prefix;
    private int cursor;

    public StepReplay(List<Saved> prefix) {
        this.prefix = List.copyOf(prefix);
        for (int i = 0; i < prefix.size(); i++) {
            Saved step = prefix.get(i);
            if (step.sequence() != i + 1 || step.output() == null || step.output().isBlank()) {
                throw new IllegalStateException("检查点缺失或重复，请重新开始写作");
            }
        }
    }

    public Saved take(int sequence, String role, String label) {
        if (sequence != cursor + 1) throw new IllegalStateException("步骤顺序错误");
        if (cursor >= prefix.size()) {
            cursor++;
            return null;
        }
        Saved step = prefix.get(cursor);
        if (!role.equals(step.role()) || !label.equals(step.label())) {
            throw new IllegalStateException("写作计划已经变化，请重新开始写作");
        }
        cursor++;
        return step;
    }

    public void requireConsumed() {
        if (cursor < prefix.size()) throw new IllegalStateException("流程提前结束，未消费全部检查点");
    }

    public static boolean resumable(String state, boolean stale, int version, int baseVersion) {
        if (version != baseVersion) return false;
        return switch (state) {
            case "PAUSED", "FAILED" -> true;
            case "QUEUED", "RUNNING" -> stale;
            default -> false;
        };
    }
}

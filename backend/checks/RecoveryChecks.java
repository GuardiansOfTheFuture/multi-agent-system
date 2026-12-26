import com.paperai.agent.AgentContext;
import com.paperai.model.enums.AgentRole;
import com.paperai.service.recovery.StepContext;
import com.paperai.service.recovery.StepReplay;
import com.paperai.service.recovery.StepContext.Review;
import com.paperai.service.recovery.StepReplay.Saved;

import java.util.List;
import java.util.ArrayList;

/** Exercises production replay/context code on an offline, deterministic five-stage trace. */
public final class RecoveryChecks {
    private static int checks;
    private static void require(boolean condition, String problem) {
        checks++;
        if (!condition) throw new AssertionError(problem);
    }
    private static void rejects(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Invalid checkpoint was accepted");
        } catch (IllegalStateException expected) { checks++; }
    }

    private static final List<Saved> TRACE = List.of(
            new Saved(1, "RESEARCHER", "文献调研", "来源甲和乙的年份冲突", 10),
            new Saved(2, "WRITER", "方法", "本节采取分组评估", 20),
            new Saved(3, "REVIEWER", "审稿迭代#1", "严重问题：需标注冲突", 30),
            new Saved(4, "WRITER", "修改#1", "完整修订稿（日期待核验）", 40),
            new Saved(5, "POLISHER", "润色定稿", "最终稿（日期待核验）", 50));

    public static void main(String[] args) {
        for (int split = 0; split <= TRACE.size(); split++) {
            StepReplay replay = new StepReplay(TRACE.subList(0, split));
            AgentContext ctx = new AgentContext("run", "实验");
            ctx.setOutline("1. 方法");
            List<Integer> calls = new ArrayList<>();
            for (Saved planned : TRACE) {
                Saved step = replay.take(planned.sequence(), planned.role(), planned.label());
                if (step == null) {
                    calls.add(planned.sequence());
                    step = planned;
                }
                String prompt = step.sequence() == 2 ? StepContext.sectionPrompt(ctx, "方法") : "下一步";
                if (step.sequence() == 2) require(prompt.contains("年份冲突"), "research missing");
                if (step.sequence() == 3) require(StepContext.draft(ctx).contains("分组评估"), "section missing");
                if (step.sequence() == 4) require(ctx.getReviewComments().size() == 1, "review missing");
                if (step.sequence() == 5) require(StepContext.draft(ctx).startsWith("完整修订稿"), "revision missing");
                StepContext.apply(ctx, AgentRole.valueOf(step.role()), step.label(), prompt, step.output());
            }
            replay.requireConsumed();
            require(StepContext.review(ctx) == Review.REVISE, "polishing cleared unresolved issue");
            require(calls.equals(TRACE.subList(split, TRACE.size()).stream().map(Saved::sequence).toList()),
                    "wrong replay boundary");
            require(StepContext.finalDraft(ctx).equals(TRACE.getLast().output()), "final draft changed");
        }
        require(StepContext.assess("### 严重问题\n- 无。\n### 一般问题\n表格布局") == Review.CLEAR, "empty heading");
        require(StepContext.assess("### 严重问题\n- 来源存在冲突\n### 一般问题") == Review.REVISE, "missed review");
        require(StepContext.assess("严重问题：核实日期") == Review.REVISE, "inline review");
        require(StepContext.assess("严重问题：无\n- 数值冲突") == Review.REVISE, "mixed feedback");
        require(StepContext.assess("总体评价：建议发表") == Review.UNPARSED, "missing section");
        require(StepContext.assess("### 严重问题\n### 一般问题\n措辞") == Review.UNPARSED, "blank verdict");
        AgentContext test = new AgentContext("sample", "样例");
        require(StepContext.review(test) == Review.NOT_REQUESTED, "unrequested review");
        StepContext.apply(test, AgentRole.REVIEWER, "审稿迭代#1", "", "严重问题：日期冲突");
        StepContext.apply(test, AgentRole.WRITER, "修改#1", "修改", "已解决");
        require(StepContext.review(test).pending(), "writer self-certified");
        StepContext.apply(test, AgentRole.REVIEWER, "审稿迭代#2", "", "### 严重问题\n- 无");
        require(!StepContext.review(test).pending(), "resolved issue retained");
        StepContext.apply(test, AgentRole.POLISHER, "润色定稿", "润色",
                "### 润色后文本\n# 正文\n### 第三节\n结论\n### 修改说明\n措辞");
        require(StepContext.finalDraft(test).equals("# 正文\n### 第三节\n结论"), "editor notes leaked");
        rejects(() -> new StepReplay(List.of(TRACE.get(1))));
        rejects(() -> new StepReplay(List.of(TRACE.getFirst(), TRACE.getFirst())));
        rejects(() -> new StepReplay(List.of(new Saved(1, "A", "N", " ", 0))));
        rejects(() -> new StepReplay(TRACE).take(1, "WRITER", "文献调研"));
        rejects(() -> new StepReplay(TRACE).take(1, "RESEARCHER", "错误"));
        rejects(() -> new StepReplay(TRACE).take(2, "RESEARCHER", "文献调研"));
        rejects(() -> new StepReplay(TRACE).requireConsumed());
        for (String state : List.of("RUNNING", "QUEUED", "FAILED", "PAUSED", "COMPLETED", "REVIEW_REQUIRED")) {
            require(!StepReplay.resumable(state, true, 8, 7), "version mismatch");
            require(StepReplay.resumable(state, false, 7, 7) == List.of("FAILED", "PAUSED").contains(state),
                    "incorrect normal transition");
            require(StepReplay.resumable(state, true, 7, 7) == !List.of("COMPLETED", "REVIEW_REQUIRED").contains(state), "stale lease");
        }
        System.out.printf("%d assertions passed, all %d replay boundaries checked.%n", checks, TRACE.size() + 1);
    }
}

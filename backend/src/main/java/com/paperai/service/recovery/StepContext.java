package com.paperai.service.recovery;

import com.paperai.agent.AgentContext;
import com.paperai.model.enums.AgentRole;

/** Identical context transitions for live results and replayed results. */
public final class StepContext {
    private StepContext() {}

    public static void apply(AgentContext ctx, AgentRole role, String label, String prompt, String output) {
        switch (role) {
            case RESEARCHER -> ctx.setResearchOutput(output);
            case WRITER -> {
                if (prompt.startsWith("请撰写论文的【")) ctx.addSection(label, output);
                else ctx.setAttribute("revision", output);
            }
            case REVIEWER -> ctx.addReviewComment(clip(output, 500));
            case POLISHER -> ctx.setAttribute("polished", polishedBody(output));
            default -> { }
        }
    }

    /** The review template always contains the heading, even with no serious issues. */
    public static boolean needsRevision(String review) {
        if (review == null) return false;
        boolean inSection = false;
        for (String line : review.lines().toList()) {
            String normalized = line.strip().replace("**", "");
            if (normalized.matches("^#{1,6}\\s+.*") && inSection) break;
            normalized = normalized.replaceFirst("^[#\\s>*-]+", "");
            if (normalized.startsWith("严重问题")) {
                inSection = true;
                normalized = normalized.substring(4).replaceFirst("^[：:\\s-]+", "");
            }
            if (!inSection || normalized.isBlank()) continue;
            if (!normalized.matches("^(无|暂无|没有|未发现|不存在|未见)(明显|任何)?(严重问题)?[。.!！]?$"))
                return true;
        }
        return false;
    }

    private static String polishedBody(String output) {
        String[] parts = output.split("(?m)^#{1,6}[ \\t]+润色后文本[ \\t]*\\r?$", 2);
        if (parts.length == 1) return output;
        return parts[1].split("(?m)^#{1,6}[ \\t]+(?:修改说明|总体评价|改进建议)[ \\t]*\\r?$", 2)[0].strip();
    }

    public static String sectionPrompt(AgentContext ctx, String section) {
        String notes = ctx.getResearchOutput();
        return "请撰写论文的【" + section + "】章节。\n研究主题：" + ctx.getTopic()
                + "\n大纲：\n" + ctx.getOutline()
                + (notes == null ? "" : "\n调研材料（待核实）：\n" + clip(notes, 4000))
                + "\n证据冲突时标记争议，缺失信息标为待补。不得虚构数据或出处。";
    }

    public static String draft(AgentContext ctx) {
        String revised = ctx.getAttribute("revision");
        if (revised != null && !revised.isBlank()) return revised;
        StringBuilder text = new StringBuilder("# ").append(ctx.getTopic()).append("\n\n");
        if (ctx.getAbstractText() != null) text.append("## 摘要\n").append(ctx.getAbstractText()).append("\n\n");
        ctx.getSections().forEach((t, c) -> text.append("## ").append(t).append("\n").append(c).append("\n\n"));
        return text.toString();
    }

    public static String finalDraft(AgentContext ctx) {
        String polished = ctx.getAttribute("polished");
        return polished == null || polished.isBlank() ? draft(ctx) : polished;
    }

    private static String clip(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }
}

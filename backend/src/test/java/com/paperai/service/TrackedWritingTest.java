package com.paperai.service;

import com.paperai.agent.AgentExecutor;
import com.paperai.event.StepEventPublisher;
import com.paperai.model.dto.PaperWritingRequestDTO;
import com.paperai.model.entity.Paper;
import com.paperai.model.entity.Task;
import com.paperai.model.enums.TaskStatus;
import com.paperai.service.impl.OrchestratorServiceImpl;
import com.paperai.service.recovery.StepReplay;
import com.paperai.service.recovery.WriteRuns;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TrackedWritingTest {
    @Mock WriteRuns runs;
    @Mock PaperService papers;
    @Mock AgentExecutor executor;
    @Mock AgentTaskService tasks;
    @Mock StepEventPublisher events;
    @Mock KnowledgeService knowledge;
    @InjectMocks OrchestratorServiceImpl orchestrator;

    @Test
    void failedSecondSectionResumesWithOriginalFirstSection() {
        var request = new PaperWritingRequestDTO();
        request.setTopic("主题");
        request.setSections(List.of("背景", "方法"));
        request.setFlowId("write_only");
        var first = new WriteRuns.Ticket(7L, "run", "first", 0, request);
        var resume = new WriteRuns.Ticket(7L, "run", "next", 0, request);
        Paper paper = new Paper();
        paper.setUserId(5L);
        when(papers.getPaperById(7L)).thenReturn(paper);
        when(knowledge.augment(anyString(), eq(5L))).thenAnswer(inv -> inv.getArgument(0));
        when(tasks.createTask(eq(7L), anyString(), anyInt(), anyString(), eq(0)))
                .thenAnswer(inv -> {
                    Task task = new Task();
                    task.setId(((Integer) inv.getArgument(2)).longValue());
                    return task;
                });
        when(runs.replay(first)).thenReturn(new StepReplay(List.of()));
        when(runs.replay(resume)).thenReturn(new StepReplay(List.of(
                new StepReplay.Saved(1, "WRITER", "背景", "已完成背景", 15))));
        when(executor.executeStream(any(), anyString(), any()))
                .thenReturn("已完成背景").thenThrow(new IllegalStateException("模拟中断"))
                .thenReturn("方法正文", "完整润色稿", "审核通过");

        assertThrows(IllegalStateException.class, () -> orchestrator.executeTracked(first));
        verify(tasks).updateStatus(2L, TaskStatus.FAILED);
        verify(runs, never()).finish(any(), any(), anyBoolean());
        orchestrator.executeTracked(resume);

        verify(executor, times(1)).executeStream(any(), contains("【背景】"), any());
        verify(executor, times(2)).executeStream(any(), contains("【方法】"), any());
        verify(executor).executeStream(any(), argThat(s -> s.contains("已完成背景")
                && s.contains("方法正文")), any());
        verify(runs).finish(resume, "完整润色稿", false);
        verify(events).publishComplete(7L);
    }

    @Test
    void replayedObjectionUsesResearchAndCannotBeClearedByPolishing() {
        var req = new PaperWritingRequestDTO();
        req.setTopic("教材版本");
        req.setSections(List.of("背景"));
        req.setFlowId("standard");
        req.setMaxReviewRounds(2);
        var ticket = new WriteRuns.Ticket(7L, "run", "retry", 0, req);
        var paper = new Paper();
        paper.setUserId(5L);
        when(papers.getPaperById(7L)).thenReturn(paper);
        when(knowledge.augment(anyString(), eq(5L))).thenAnswer(inv -> inv.getArgument(0));
        when(tasks.createTask(eq(7L), anyString(), anyInt(), anyString(), eq(0)))
                .thenAnswer(inv -> {
                    var task = new Task();
                    task.setId(((Integer) inv.getArgument(2)).longValue());
                    return task;
                });
        when(runs.replay(ticket)).thenReturn(new StepReplay(List.of(
                new StepReplay.Saved(1, "SUPERVISOR", "选题评估", "可行", 10),
                new StepReplay.Saved(2, "RESEARCHER", "文献调研", "资料甲为2018，资料乙为2019", 10),
                new StepReplay.Saved(3, "SUPERVISOR", "大纲审阅", "通过", 10),
                new StepReplay.Saved(4, "WRITER", "背景", "初稿只采用2019", 10),
                new StepReplay.Saved(5, "REVIEWER", "审稿迭代#1", "严重问题：年份矛盾", 10))));
        when(executor.executeStream(any(), anyString(), any()))
                .thenReturn("修订稿待核验", "### 严重问题\n- 仍缺原文", "润色稿", "可以提交");
        orchestrator.executeTracked(ticket);
        verify(executor, times(4)).executeStream(any(), anyString(), any());
        verify(executor).executeStream(any(), argThat(text -> text.contains("年份矛盾")
                && text.contains("资料甲") && text.contains("初稿只采用2019")), any());
        verify(executor).executeStream(any(), argThat(text -> text.contains("修订稿待核验")
                && text.contains("资料乙")), any());
        verify(runs).finish(ticket, "润色稿", true);
    }
}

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
        verify(runs, never()).finish(any(), any());
        orchestrator.executeTracked(resume);

        verify(executor, times(1)).executeStream(any(), contains("【背景】"), any());
        verify(executor, times(2)).executeStream(any(), contains("【方法】"), any());
        verify(executor).executeStream(any(), argThat(s -> s.contains("已完成背景")
                && s.contains("方法正文")), any());
        verify(runs).finish(resume, "完整润色稿");
        verify(events).publishComplete(7L);
    }
}

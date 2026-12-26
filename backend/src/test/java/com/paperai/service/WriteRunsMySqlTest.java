package com.paperai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paperai.common.BusinessException;
import com.paperai.config.MqConfig;
import com.paperai.event.StepEventPublisher;
import com.paperai.mq.TaskPublisher;
import com.paperai.mq.consumer.DlqConsumer;
import com.paperai.mq.consumer.PaperWriteConsumer;
import com.paperai.model.dto.PaperWritingRequestDTO;
import com.paperai.model.entity.PaperVersion;
import com.paperai.service.recovery.WriteRuns;
import com.paperai.service.recovery.WriteRuns.Ticket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Uses an isolated MySQL database initialized from backend/sql/init.sql, without starting the app. */
@EnabledIfEnvironmentVariable(named = "TEST_MYSQL_JDBC_URL", matches = "jdbc:mysql:.*")
class WriteRunsMySqlTest {
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private WriteRuns runs;
    private PaperService papers;
    private long id;
    private final PaperWritingRequestDTO original = new PaperWritingRequestDTO();

    @BeforeEach
    void init() {
        var source = new DriverManagerDataSource(System.getenv("TEST_MYSQL_JDBC_URL"),
                System.getenv("TEST_MYSQL_USER"), System.getenv("TEST_MYSQL_PASSWORD"));
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        papers = mock(PaperService.class);
        runs = new WriteRuns(db, new ObjectMapper(), papers);
        original.setTopic("断点测试-" + UUID.randomUUID());
        original.setSections(List.of("背景", "结论"));
        db.update("INSERT INTO paper(title) VALUES (?)", original.getTopic());
        id = db.queryForObject("SELECT id FROM paper WHERE title=?", Long.class, original.getTopic());
    }

    @AfterEach
    void cleanup() {
        if (id == 0) return;
        db.update("DELETE FROM task WHERE paper_id=?", id);
        db.update("DELETE FROM paper WHERE id=?", id);
    }

    private <T> T inTx(Supplier<T> action) {
        return tx.execute(status -> action.get());
    }

    private long task(int order) {
        db.update("""
                INSERT INTO task(paper_id,agent_role,sort_order,description,status)
                VALUES (?,'WRITER',?,?,'IN_PROGRESS')
                """, id, order, order == 1 ? "背景" : "结论");
        return db.queryForObject("SELECT MAX(id) FROM task WHERE paper_id=?", Long.class, id);
    }

    private void save(Ticket t, long taskId, String content) {
        tx.executeWithoutResult(s -> runs.checkpoint(t, taskId, content, 42));
    }

    @Test
    void concurrentDeliveriesClaimOnceAndPausedWorkerCannotWrite() throws Exception {
        var ticket = inTx(() -> runs.start(id, original));
        var start = new CyclicBarrier(2);
        Callable<Ticket> claim = () -> {
            start.await(10, TimeUnit.SECONDS);
            return inTx(() -> runs.claim(id, ticket.attemptId()));
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(claim);
            var b = pool.submit(claim);
            var winners = java.util.stream.Stream.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS))
                    .filter(Objects::nonNull).toList();
            assertEquals(1, winners.size());
        }

        long first = task(1);
        long late = task(2);
        save(ticket, first, "原背景");
        assertTrue(inTx(() -> runs.pause(id)).booleanValue());
        assertTrue(runs.progress(id).resumable());
        assertThrows(WriteRuns.Superseded.class, () -> save(ticket, late, "旧结论"));
        original.setSections(List.of("页面改写的参数"));
        var next = inTx(() -> runs.resume(id));
        assertEquals(ticket.runId(), next.runId());
        assertNotEquals(ticket.attemptId(), next.attemptId());
        assertEquals(List.of("背景", "结论"), next.request().getSections());
        assertThrows(BusinessException.class, () -> inTx(() -> runs.resume(id)));
        assertNull(inTx(() -> runs.claim(id, ticket.attemptId())));
        assertNotNull(inTx(() -> runs.claim(id, next.attemptId())));
        assertFalse(inTx(() -> runs.fail(id, ticket.attemptId())).booleanValue());
        assertThrows(WriteRuns.Superseded.class, () -> save(ticket, late, "迟到的输出"));
        assertThrows(WriteRuns.Superseded.class, () ->
                tx.executeWithoutResult(s -> runs.finish(ticket, "旧稿", false)));
        verify(papers, never()).saveVersion(anyLong(), any(), any(), any(), any(), any());
        var prefix = runs.replay(next);
        assertEquals("原背景", prefix.take(1, "WRITER", "背景").output());
        assertNull(prefix.take(2, "WRITER", "结论"));
        assertEquals(1, runs.progress(id).completedSteps());

        long last = task(2);
        save(next, last, "新结论");
        var version = new PaperVersion();
        version.setVersionNo(1);
        when(papers.saveVersion(id, "REVIEWED", "审稿意见待复核", "新稿", "AGENT", null)).thenReturn(version);
        tx.executeWithoutResult(s -> runs.finish(next, "新稿", true));
        assertEquals("REVIEW_REQUIRED", runs.progress(id).state());
        assertFalse(runs.progress(id).resumable());
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM task WHERE paper_id=? AND version_no=1",
                Integer.class, id));
        assertNull(db.queryForObject("SELECT output_data FROM task WHERE id=?", String.class, late));
        assertNull(inTx(() -> runs.claim(id, next.attemptId())));
        assertFalse(inTx(() -> runs.fail(id, next.attemptId())).booleanValue());
    }

    @Test
    void staleLeaseCanBeReclaimedButChangedManuscriptCannotBeOverwritten() {
        var ticket = inTx(() -> runs.start(id, original));
        db.update("UPDATE paper_write_run SET touched_at=NOW() - INTERVAL 31 MINUTE WHERE paper_id=?", id);
        assertTrue(runs.progress(id).resumable());
        var next = inTx(() -> runs.resume(id));
        assertNull(inTx(() -> runs.claim(id, ticket.attemptId())));
        assertNotNull(inTx(() -> runs.claim(id, next.attemptId())));
        long step = task(1);
        db.update("UPDATE paper SET current_version=1 WHERE id=?", id);
        assertThrows(BusinessException.class, () -> runs.requireActive(next));
        assertThrows(BusinessException.class, () -> save(next, step, "无效"));
        assertThrows(BusinessException.class, () -> tx.executeWithoutResult(s -> runs.finish(next, "无效", false)));
        assertTrue(inTx(() -> runs.fail(id, next.attemptId())).booleanValue());
        assertThrows(BusinessException.class, () -> inTx(() -> runs.resume(id)));
        assertFalse(runs.progress(id).resumable());
        verify(papers, never()).saveVersion(anyLong(), any(), any(), any(), any(), any());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TEST_RABBIT_PORT", matches = "[0-9]+")
    void brokerRoutesFailureToDeadLettersAndAcknowledgesDuplicateResume() {
        // Use the production publisher, queues, listeners and @Transactional service. No model calls.
        var observed = spy(runs);
        var writer = mock(OrchestratorService.class);
        var events = mock(StepEventPublisher.class);
        var version = new PaperVersion();
        version.setVersionNo(1);
        when(papers.saveVersion(id, "FINAL", "论文终稿", "恢复稿", "AGENT", null)).thenReturn(version);

        try (var app = new AnnotationConfigApplicationContext()) {
            app.registerBean(PlatformTransactionManager.class, tx::getTransactionManager);
            app.registerBean(WriteRuns.class, () -> observed);
            app.registerBean(OrchestratorService.class, () -> writer);
            app.registerBean(StepEventPublisher.class, () -> events);
            app.registerBean(PaperService.class, () -> papers);
            app.register(TestWritingBroker.class, MqConfig.class, TaskPublisher.class,
                    PaperWriteConsumer.class, DlqConsumer.class);
            app.refresh();
            var admin = app.getBean(RabbitAdmin.class);
            admin.initialize();
            var tracked = app.getBean(WriteRuns.class);
            var publisher = app.getBean(TaskPublisher.class);
            var listeners = app.getBean(RabbitListenerEndpointRegistry.class).getListenerContainers();
            assertEquals(2, listeners.size());
            listeners.forEach(listener -> listener.start());

            var first = tracked.start(id, original);
            doThrow(new IllegalStateException("simulated interruption"))
                    .doAnswer(call -> {
                        tracked.finish(call.getArgument(0), "恢复稿", false);
                        return null;
                    }).when(writer).executeTracked(any());
            publisher.publishPaperWrite(id, 5L, original, first.attemptId());

            // Once in the write consumer and once in the DLQ. Only the first state transition wins.
            await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
                verify(observed, times(2)).fail(id, first.attemptId());
                assertEquals("FAILED", tracked.progress(id).state());
            });
            verify(events, times(1)).publishError(eq(id), anyString());

            var next = tracked.resume(id);
            publisher.publishPaperWrite(id, 5L, original, next.attemptId());
            publisher.publishPaperWrite(id, 5L, original, next.attemptId());
            await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
                verify(observed, times(2)).claim(id, next.attemptId());
                assertEquals("COMPLETED", tracked.progress(id).state());
            });
            listeners.forEach(listener -> listener.stop());
            verify(writer, times(2)).executeTracked(any());
            verify(papers, times(1)).saveVersion(id, "FINAL", "论文终稿", "恢复稿", "AGENT", null);
            assertEquals(0, admin.getQueueInfo("paperai.q.paper.write").getMessageCount());
            assertEquals(0, admin.getQueueInfo(MqConfig.DLQ).getMessageCount());
        }
    }
}

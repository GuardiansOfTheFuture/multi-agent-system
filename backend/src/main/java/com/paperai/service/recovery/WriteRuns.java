package com.paperai.service.recovery;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paperai.common.BusinessException;
import com.paperai.model.dto.PaperWritingRequestDTO;
import com.paperai.service.PaperService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * One current preset run per paper. The request is immutable across attempts.
 * No transaction spans a model call or a RabbitMQ publish.
 */
@Service
public class WriteRuns {
    public record Ticket(long paperId, String runId, String attemptId, int version,
                         PaperWritingRequestDTO request) {}
    public record Progress(String state, int completedSteps, boolean resumable, String attemptId) {}
    private record Row(String runId, String attempt, int version, String request,
                       String state, boolean stale) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final PaperService papers;

    public WriteRuns(JdbcTemplate jdbc, ObjectMapper json, PaperService papers) {
        this.jdbc = jdbc;
        this.json = json;
        this.papers = papers;
    }

    private Row read(long paperId, boolean lock) {
        var rows = jdbc.query("""
                SELECT run_id, attempt_id, base_version, request_json, state,
                       touched_at < CURRENT_TIMESTAMP(6) - INTERVAL 30 MINUTE AS stale
                  FROM paper_write_run WHERE paper_id=?
                """ + (lock ? " FOR UPDATE" : ""),
                (r, n) -> new Row(r.getString(1), r.getString(2), r.getInt(3),
                        r.getString(4), r.getString(5), r.getBoolean(6)), paperId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private int version(long paperId, boolean lock) {
        return jdbc.queryForObject("SELECT current_version FROM paper WHERE id=?" +
                (lock ? " FOR UPDATE" : ""), Integer.class, paperId);
    }

    // Always lock paper before its run when updating both.
    @Transactional
    public Ticket start(long paperId, PaperWritingRequestDTO request) {
        if (request.getTopic() == null || request.getTopic().isBlank())
            throw new BusinessException(400, "请填写论文主题");
        int version = version(paperId, true);
        Row old = read(paperId, true);
        if (old != null && active(old) && !old.stale())
            throw new BusinessException(409, "该论文已在排队或写作中");
        jdbc.update("DELETE FROM paper_write_run WHERE paper_id=?", paperId);
        papers.updateStatus(paperId, "WRITING");
        // The editable graph has different execution semantics. Never reuse a preset prefix there.
        if (request.getFlowId() != null && request.getFlowId().startsWith("custom-")) return null;
        String run = UUID.randomUUID().toString();
        String attempt = UUID.randomUUID().toString();
        try {
            jdbc.update("""
                    INSERT INTO paper_write_run(paper_id,run_id,attempt_id,base_version,request_json,state)
                    VALUES (?,?,?,?,?,'QUEUED')
                    """, paperId, run, attempt, version, json.writeValueAsString(request));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("无法保存写作参数", e);
        }
        return new Ticket(paperId, run, attempt, version, request);
    }

    private static boolean active(Row row) {
        return row.state().equals("RUNNING") || row.state().equals("QUEUED");
    }

    public Progress progress(long id) {
        Row row = read(id, false);
        if (row == null) return new Progress("NONE", 0, false, null);
        int count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM task WHERE paper_id=? AND input_data=? AND status='COMPLETED'
                """, Integer.class, id, marker(row.runId()));
        return new Progress(row.state(), count,
                StepReplay.resumable(row.state(), row.stale(), version(id, false), row.version()), row.attempt());
    }

    private PaperWritingRequestDTO decode(Row row) {
        try {
            return json.readValue(row.request(), PaperWritingRequestDTO.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取原始写作参数", e);
        }
    }

    @Transactional
    public Ticket resume(long id) {
        int current = version(id, true);
        Row row = read(id, true);
        if (row == null || !StepReplay.resumable(row.state(), row.stale(), current, row.version()))
            throw new BusinessException(409, "没有可恢复的预设流程，或论文版本已变化");
        String attempt = UUID.randomUUID().toString();
        jdbc.update("""
                UPDATE paper_write_run SET attempt_id=?, state='QUEUED', touched_at=CURRENT_TIMESTAMP(6)
                 WHERE paper_id=?
                """, attempt, id);
        papers.updateStatus(id, "WRITING");
        return new Ticket(id, row.runId(), attempt, current, decode(row));
    }

    /** A redelivery or superseded message does not run another model. */
    @Transactional
    public Ticket claim(long id, String attempt) {
        int changed = jdbc.update("""
                UPDATE paper_write_run SET state='RUNNING', touched_at=CURRENT_TIMESTAMP(6)
                 WHERE paper_id=? AND attempt_id=? AND state='QUEUED'
                """, id, attempt);
        if (changed == 0) return null;
        Row row = read(id, true);
        return new Ticket(id, row.runId(), attempt, row.version(), decode(row));
    }

    public void requireActive(Ticket t) {
        var versions = jdbc.queryForList("""
                SELECT p.current_version FROM paper p JOIN paper_write_run w ON p.id=w.paper_id
                 WHERE w.paper_id=? AND w.attempt_id=? AND w.state='RUNNING'
                """, Integer.class, t.paperId(), t.attemptId());
        if (versions.isEmpty()) throw new Superseded();
        if (versions.getFirst() != t.version()) throw new BusinessException(409, "论文版本已变化");
    }

    private static String marker(String run) { return "preset-v1:" + run; }

    public StepReplay replay(Ticket t) {
        List<StepReplay.Saved> steps = jdbc.query("""
                SELECT sort_order, agent_role, description, output_data, duration_ms
                  FROM task WHERE paper_id=? AND version_no=? AND input_data=? AND status='COMPLETED'
                 ORDER BY sort_order
                """, (r, n) -> new StepReplay.Saved(r.getInt(1), r.getString(2), r.getString(3),
                        r.getString(4), r.getLong(5)), t.paperId(), t.version(), marker(t.runId()));
        return new StepReplay(steps);
    }

    private void check(Ticket t) {
        int current = version(t.paperId(), true);
        Row row = read(t.paperId(), true);
        if (row == null || !row.attempt().equals(t.attemptId()) || !row.state().equals("RUNNING"))
            throw new Superseded();
        if (current != t.version()) throw new BusinessException(409, "论文版本已变化");
    }

    @Transactional
    public void checkpoint(Ticket t, long taskId, String output, long elapsed) {
        check(t);
        int changed = jdbc.update("""
                UPDATE task SET output_data=?, duration_ms=?, status='COMPLETED', input_data=?,
                                completed_at=CURRENT_TIMESTAMP
                 WHERE id=? AND paper_id=? AND version_no=? AND status='IN_PROGRESS'
                """, output, elapsed, marker(t.runId()), taskId, t.paperId(), t.version());
        if (changed != 1) throw new IllegalStateException("步骤结果未写入检查点");
        jdbc.update("UPDATE paper_write_run SET touched_at=CURRENT_TIMESTAMP(6) WHERE paper_id=?", t.paperId());
    }

    @Transactional
    public void finish(Ticket t, String draft, boolean pendingReview) {
        check(t);
        var saved = papers.saveVersion(t.paperId(), pendingReview ? "REVIEWED" : "FINAL",
                pendingReview ? "审稿意见待复核" : "论文终稿", draft, "AGENT", null);
        // Only the completed steps of this run belong to the newly created version.
        jdbc.update("""
                UPDATE task SET version_no=? WHERE paper_id=? AND input_data=? AND status='COMPLETED'
                """, saved.getVersionNo(), t.paperId(), marker(t.runId()));
        papers.updateStatus(t.paperId(), "COMPLETED");
        jdbc.update("UPDATE paper_write_run SET state=? WHERE paper_id=?",
                pendingReview ? "REVIEW_REQUIRED" : "COMPLETED", t.paperId());
    }

    @Transactional
    public boolean pause(long id) {
        version(id, true);
        Row row = read(id, true);
        if (row == null) return false;
        if (!active(row)) throw new BusinessException(409, "当前没有运行中的任务");
        jdbc.update("UPDATE paper_write_run SET state='PAUSED' WHERE paper_id=?", id);
        papers.updateStatus(id, "PAUSED");
        return true;
    }

    @Transactional
    public boolean fail(long id, String attempt) {
        if (jdbc.queryForList("SELECT id FROM paper WHERE id=? FOR UPDATE", Long.class, id).isEmpty())
            return false;
        int changed = jdbc.update("""
                UPDATE paper_write_run SET state='FAILED'
                 WHERE paper_id=? AND attempt_id=? AND state IN ('QUEUED','RUNNING')
                """, id, attempt);
        if (changed != 0) papers.updateStatus(id, "FAILED");
        return changed != 0;
    }

    public static final class Superseded extends RuntimeException {}
}

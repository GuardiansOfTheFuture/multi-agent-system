package com.paperai.mq.consumer;

import com.paperai.event.StepEventPublisher;
import com.paperai.model.dto.PaperWritingRequestDTO;
import com.paperai.mq.TaskMessage;
import com.paperai.service.OrchestratorService;
import com.paperai.service.recovery.WriteRuns;
import com.rabbitmq.client.Channel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import jakarta.annotation.Resource;
import java.io.IOException;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class PaperWriteConsumer {

    @Resource private WriteRuns writeRuns;
    @Resource private OrchestratorService orchestratorService;
    @Resource private StepEventPublisher stepEventPublisher;

    @RabbitListener(ackMode = "MANUAL", queues = "paperai.q.paper.write", concurrency = "1-3")
    public void handlePaperWrite(TaskMessage message, Channel channel,
                                  @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        log.info("[MQ] 开始处理论文写作: paperId={}, taskId={}, retry={}",
                message.getPaperId(), message.getTaskId(), message.getRetryCount());

        if (message.getPayload() != null && Boolean.TRUE.equals(message.getPayload().get("presetCheckpoint"))) {
            handlePreset(message, channel, deliveryTag);
            return;
        }
        try {
            Map<String, Object> payload = message.getPayload();
            PaperWritingRequestDTO req = new PaperWritingRequestDTO();
            req.setTopic((String) payload.get("topic"));
            req.setDescription((String) payload.get("description"));
            req.setKeywords((String) payload.get("keywords"));
            req.setFlowId((String) payload.get("flowId"));
            req.setKgId(payload.get("kgId") != null ? ((Number) payload.get("kgId")).longValue() : null);
            req.setMaxReviewRounds(payload.get("maxReviewRounds") != null
                    ? ((Number) payload.get("maxReviewRounds")).intValue() : 3);
            Object sections = payload.get("sections");
            if (sections instanceof List<?> list && !list.isEmpty()) {
                req.setSections(list.stream().map(Object::toString).toList());
            }
            req.setRequirements((String) payload.get("requirements"));

            orchestratorService.executeAsync(message.getPaperId(), req);

            channel.basicAck(deliveryTag, false);
            log.info("[MQ] 论文写作完成: paperId={}", message.getPaperId());
        } catch (Exception e) {
            log.error("[MQ] 论文写作失败: paperId={}, error={}", message.getPaperId(), e.getMessage(), e);
            try {
                stepEventPublisher.publishError(message.getPaperId(),
                        e.getMessage() != null ? e.getMessage() : "写作任务异常");
            } catch (Exception ignored) {}
            channel.basicNack(deliveryTag, false, false);
        }
    }

    private void handlePreset(TaskMessage msg, Channel channel, long tag) throws IOException {
        long id = msg.getPaperId();
        try {
            WriteRuns.Ticket ticket = writeRuns.claim(id, msg.getTaskId());
            if (ticket != null) orchestratorService.executeTracked(ticket);
        } catch (WriteRuns.Superseded stopped) {
            log.info("已暂停或替换本次执行 paperId={}", id);
        } catch (Exception e) {
            log.error("预设流程执行失败 paperId={}", id, e);
            try {
                if (writeRuns.fail(id, msg.getTaskId())) {
                    stepEventPublisher.publishError(id, "写作失败，可从上一个检查点继续");
                }
            } catch (RuntimeException updateFailure) {
                log.error("标记失败状态异常 paperId={}", id, updateFailure);
            } finally {
                // Route to the DLQ. Recovery is explicit: a retry can incur model charges.
                channel.basicNack(tag, false, false);
            }
            return;
        }
        // Duplicate deliveries, cancellations and successful runs are all terminal for this message.
        channel.basicAck(tag, false);
    }
}

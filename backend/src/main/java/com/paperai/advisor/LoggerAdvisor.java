package com.paperai.advisor;

import java.math.BigDecimal;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.advisor.api.*;
import reactor.core.publisher.Flux;

/** One usage record per call or subscription. Never log prompts, replies or credentials. */
public class LoggerAdvisor implements CallAroundAdvisor, StreamAroundAdvisor {
    private static final Logger log = LoggerFactory.getLogger(LoggerAdvisor.class);
    private final int order;

    public LoggerAdvisor() { this(0); }
    public LoggerAdvisor(int order) { this.order = order; }

    static final class Meter {
        private final long start = System.nanoTime();
        private String model = "unknown";
        private long input = -1;
        private long output = -1;

        void accept(AdvisedResponse event) {
            if (event == null || event.response() == null) return;
            var metadata = event.response().getMetadata();
            if (metadata == null) return;
            if (metadata.getModel() != null && !metadata.getModel().isBlank()) model = metadata.getModel();
            var usage = metadata.getUsage();
            if (usage != null) record(usage.getPromptTokens(), usage.getCompletionTokens());
        }

        // Streaming providers can repeat cumulative counts or end with an empty chunk.
        void record(Number prompt, Number completion) {
            if (prompt == null || completion == null || prompt.longValue() < 0 || completion.longValue() < 0) return;
            if (prompt.longValue() == 0 && completion.longValue() == 0) return;
            input = Math.max(input, prompt.longValue());
            output = Math.max(output, completion.longValue());
        }

        String estimate(String inputRate, String outputRate) {
            if (input < 0 || output < 0 || inputRate == null || outputRate == null) return "unknown";
            try {
                var in = new BigDecimal(inputRate);
                var out = new BigDecimal(outputRate);
                if (in.signum() < 0 || out.signum() < 0 || Math.abs((long) in.scale()) > 12
                        || Math.abs((long) out.scale()) > 12) return "unknown";
                return in.multiply(BigDecimal.valueOf(input)).add(out.multiply(BigDecimal.valueOf(output)))
                        .movePointLeft(6).stripTrailingZeros().toPlainString();
            } catch (NumberFormatException ex) {
                return "unknown";
            }
        }

        void finish(String status) {
            String cost = model.equals(System.getenv("LLM_PRICE_MODEL")) && !"unknown".equals(model)
                    ? estimate(System.getenv("LLM_INPUT_CNY_PER_MILLION"), System.getenv("LLM_OUTPUT_CNY_PER_MILLION"))
                    : "unknown";
            log.info("llm_usage model={} status={} input_tokens={} output_tokens={} estimated_cny={} elapsed_ms={}",
                    model.replaceAll("[^A-Za-z0-9_./:-]", "_"), status, input < 0 ? "unknown" : input,
                    output < 0 ? "unknown" : output, cost, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }
    }

    @Override
    public AdvisedResponse aroundCall(AdvisedRequest request, CallAroundAdvisorChain chain) {
        var meter = new Meter();
        var status = "error";
        try {
            var response = chain.nextAroundCall(request);
            meter.accept(response);
            if (response != null && response.response() != null) status = "ok";
            return response;
        } finally {
            meter.finish(status);
        }
    }

    @Override
    public Flux<AdvisedResponse> aroundStream(AdvisedRequest request, StreamAroundAdvisorChain chain) {
        return Flux.defer(() -> {
            var meter = new Meter();
            return Flux.defer(() -> chain.nextAroundStream(request))
                    .doOnNext(meter::accept)
                    .doFinally(signal -> meter.finish(signal.name()));
        });
    }

    @Override public String getName() { return "LoggerAdvisor"; }
    @Override public int getOrder() { return order; }
}

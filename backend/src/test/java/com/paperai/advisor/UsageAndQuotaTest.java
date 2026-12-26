package com.paperai.advisor;

import com.paperai.common.BusinessException;
import com.paperai.service.WritingQuota;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.Redisson;
import org.redisson.config.Config;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;

class UsageAndQuotaTest {
    @Test
    void cumulativeChunksAreCountedOnceAndAbsentUsageIsUnknown() {
        var meter = new LoggerAdvisor.Meter();
        meter.record(0, 0);
        assertEquals("unknown", meter.estimate("1", "2"));
        meter.record(100, 10);
        meter.record(100, 20);
        meter.record(100, 20);
        meter.record(0, 0);
        assertEquals("0.00014", meter.estimate("1", "2"));
        assertEquals("unknown", meter.estimate(null, "2"));
        assertEquals("unknown", meter.estimate("-1", "2"));
        assertEquals("unknown", meter.estimate("invalid", "2"));
    }

    @Test
    void quotaIsOptionalAndExplicit() {
        new WritingQuota(Optional.empty(), 0).check(1L);
        assertThrows(IllegalStateException.class, () -> new WritingQuota(Optional.empty(), 3));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TEST_REDIS_PORT", matches = "[0-9]+")
    void parallelRequestsShareOneWindowOnlyForTheSameOwner() {
        var config = new Config();
        config.useSingleServer().setAddress("redis://127.0.0.1:" + System.getenv("TEST_REDIS_PORT"));
        var redis = Redisson.create(config);
        try {
            var limit = new WritingQuota(Optional.of(redis), 3);
            long id = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
            long accepted = IntStream.range(0, 12).parallel().filter(i -> {
                try { limit.check(id); return true; }
                catch (BusinessException ex) { assertEquals(429, ex.getCode()); return false; }
            }).count();
            assertEquals(3, accepted);
            limit.check(id + 1);
            long ttl = redis.getBucket("paperai:write:quota:" + id).remainTimeToLive();
            assertTrue(ttl > 0 && ttl <= 60000);
        } finally {
            redis.shutdown();
        }
    }
}

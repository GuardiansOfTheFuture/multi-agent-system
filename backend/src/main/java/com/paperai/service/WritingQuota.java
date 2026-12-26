package com.paperai.service;

import com.paperai.common.BusinessException;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

@Service
public class WritingQuota {
    private static final String INCREMENT = """
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then redis.call('EXPIRE', KEYS[1], 60) end
            return n
            """;
    private final Optional<RedissonClient> redis;
    private final int limit;

    public WritingQuota(Optional<RedissonClient> redis, @Value("${paperai.write-per-minute:0}") int limit) {
        this.redis = redis;
        this.limit = limit;
        if (limit < 0 || (limit > 0 && redis.isEmpty()))
            throw new IllegalStateException("写作限流需配置 Redis 和非负额度");
    }

    public void check(Long userId) {
        if (limit == 0) return;
        Long count;
        try {
            count = redis.orElseThrow().getScript(StringCodec.INSTANCE).eval(
                    RScript.Mode.READ_WRITE, INCREMENT, RScript.ReturnType.INTEGER,
                    List.of("paperai:write:quota:" + userId));
        } catch (RuntimeException ex) {
            throw new BusinessException(503, "写作限流服务暂不可用，请稍后重试");
        }
        if (count == null) throw new BusinessException(503, "写作限流服务暂不可用");
        if (count > limit) throw new BusinessException(429, "写作请求过于频繁，请一分钟后再试");
    }
}

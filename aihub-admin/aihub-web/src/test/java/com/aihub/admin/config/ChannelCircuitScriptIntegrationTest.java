package com.aihub.admin.config;

import com.aihub.admin.support.AbstractIntegrationTest;
import com.aihub.common.config.ChannelCircuitScript;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ChannelCircuitScriptIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private StringRedisTemplate redis;

    @Test
    void flagsMatchKeyPositionsAndRepresentExistenceAcrossTypes() {
        String prefix = "aihub:test:circuit:" + UUID.randomUUID() + ":";
        List<String> keys = List.of(prefix + "missing", prefix + "open", prefix + "hash");
        try {
            redis.opsForValue().set(keys.get(1), "OPEN", Duration.ofSeconds(30));
            redis.opsForHash().put(keys.get(2), "fixture", "present");

            List<?> flags = redis.execute(RedisScript.of(ChannelCircuitScript.READ_FLAGS, List.class), keys);

            assertThat(flags).isEqualTo(List.of(0L, 1L, 1L));
        } finally {
            redis.delete(keys);
        }
    }
}

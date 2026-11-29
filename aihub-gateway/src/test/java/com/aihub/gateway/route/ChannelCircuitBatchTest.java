package com.aihub.gateway.route;

import com.aihub.common.config.ChannelCircuitScript;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentMatchers;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SuppressWarnings("rawtypes")
class ChannelCircuitBatchTest {

    private static final List<Long> IDS = List.of(42L, 43L);
    private static final List<String> KEYS = List.of(
            "aihub:channel:circuit:42", "aihub:channel:circuit:43");

    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
    private final ChannelCircuitBreaker breaker = new ChannelCircuitBreaker(redis, clock::get);

    @Test
    void emptyInputDoesNotQueryRedis() {
        assertThat(breaker.openChannels(List.of())).isEmpty();
        verifyNoInteractions(redis);
    }

    @Test
    void aCompleteReplyIsAuthoritativeAndMatchesTheInputOrder() {
        breaker.markOpen(42L);
        clearInvocations(redis);
        when(redis.execute(ArgumentMatchers.<RedisScript<List>>any(), eq(KEYS)))
                .thenReturn(List.of(0L, 1L));

        assertThat(breaker.openChannels(IDS)).containsExactly(43L);
        verifyBatchOnly();
    }

    @ParameterizedTest
    @MethodSource("invalidReplies")
    void invalidRepliesUseTheLocalMirrorForTheEntireBatch(List<?> reply) {
        breaker.markOpen(43L);
        clearInvocations(redis);
        when(redis.execute(ArgumentMatchers.<RedisScript<List>>any(), eq(KEYS))).thenReturn(reply);

        assertThat(breaker.openChannels(IDS)).containsExactly(43L);
        verifyBatchOnly();
    }

    @Test
    void redisFailureUsesTheExistingLocalExpiry() {
        breaker.markOpen(42L);
        clock.addAndGet(30_000L);
        breaker.markOpen(43L);
        clearInvocations(redis);
        when(redis.execute(ArgumentMatchers.<RedisScript<List>>any(), eq(KEYS)))
                .thenThrow(new IllegalStateException("test Redis timeout"));

        assertThat(breaker.openChannels(IDS)).containsExactly(43L);
        verifyBatchOnly();
    }

    private static Stream<Arguments> invalidReplies() {
        return Stream.of(Arguments.of((Object) null), Arguments.of(List.of()), Arguments.of(List.of(1L)),
                Arguments.of(List.of(1L, "1")), Arguments.of(List.of(1L, 2L)),
                Arguments.of(Arrays.asList(1L, null)));
    }

    private void verifyBatchOnly() {
        verify(redis).execute(ArgumentMatchers.<RedisScript<List>>argThat(
                script -> ChannelCircuitScript.READ_FLAGS.equals(script.getScriptAsString())
                        && List.class.equals(script.getResultType())), eq(KEYS));
        verify(redis, never()).hasKey(anyString());
    }
}

package com.aihub.gateway.route;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class ChannelCircuitWriteSchedulingTest {

    private static final String KEY = "aihub:channel:circuit:42";
    private static final Duration TTL = Duration.ofSeconds(30);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    @Test
    void stalledWriteLeavesTheSubscribingEventLoopAvailable() throws Exception {
        when(redis.opsForValue()).thenReturn(values);
        var entered = new CompletableFuture<String>();
        var release = new CompletableFuture<Void>();
        doAnswer(call -> {
            entered.complete(Thread.currentThread().getName());
            release.get(15, TimeUnit.SECONDS);
            return null;
        }).when(values).set(KEY, "OPEN", TTL);

        var loop = Schedulers.newSingle("circuit-test-loop");
        var writer = Schedulers.newBoundedElastic(1, 4, "circuit-test-writer");
        try {
            var breaker = new ChannelCircuitBreaker(redis, () -> 1_000_000L, writer, Duration.ofSeconds(20));
            var response = Mono.defer(() -> {
                var mark = breaker.markOpenAsync(42L);
                assertThat(breaker.localOpenCount()).isEqualTo(1);
                verifyNoInteractions(values);
                return mark;
            }).subscribeOn(loop).toFuture();
            assertThat(entered.get(5, TimeUnit.SECONDS)).startsWith("circuit-test-writer");
            assertThat(Mono.just("alive").subscribeOn(loop).block(Duration.ofSeconds(5))).isEqualTo("alive");
            assertThat(response.isDone()).isFalse();

            release.complete(null);
            response.get(5, TimeUnit.SECONDS);
            verify(values).set(KEY, "OPEN", TTL);
        } finally {
            release.complete(null);
            writer.dispose();
            loop.dispose();
        }
    }

    @Test
    void cancellationKeepsAnAlreadySubscribedWrite() throws Exception {
        when(redis.opsForValue()).thenReturn(values);
        var queued = new CompletableFuture<Runnable>();
        var writer = Schedulers.fromExecutor(command -> queued.complete(command));
        try {
            var breaker = new ChannelCircuitBreaker(redis, () -> 1_000_000L, writer, Duration.ofSeconds(15));

            var mark = breaker.markOpenAsync(42L);
            var subscriber = mark.toFuture();
            Runnable task = queued.get(5, TimeUnit.SECONDS);
            assertThat(subscriber.cancel(true)).isTrue();

            task.run();
            mark.toFuture().get(5, TimeUnit.SECONDS);
            verify(values).set(KEY, "OPEN", TTL);
        } finally {
            writer.dispose();
        }
    }

    @Test
    void aFullWriteQueueLeavesTheLocalMarkAvailableWhenRedisHasNoAnswer() throws Exception {
        when(redis.hasKey(KEY)).thenReturn(null);
        var started = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var writer = Schedulers.newBoundedElastic(1, 1, "circuit-test-saturated");
        try {
            writer.schedule(() -> {
                started.complete(null);
                release.orTimeout(15, TimeUnit.SECONDS).join();
            });
            started.get(5, TimeUnit.SECONDS);
            writer.schedule(() -> { });

            var breaker = new ChannelCircuitBreaker(redis, () -> 1_000_000L, writer, Duration.ofSeconds(15));
            breaker.markOpenAsync(42L).toFuture().get(5, TimeUnit.SECONDS);
            assertThat(breaker.isOpen(42L)).isTrue();
            verifyNoInteractions(values);
        } finally {
            release.complete(null);
            writer.dispose();
        }
    }

    @Test
    void aTimedOutQueuedWriteDoesNotRunWhenTheWorkerBecomesAvailable() throws Exception {
        when(redis.hasKey(KEY)).thenReturn(null);
        when(redis.opsForValue()).thenReturn(values);
        var queued = new CompletableFuture<Runnable>();
        var writer = Schedulers.fromExecutor(command -> queued.complete(command));
        try {
            var breaker = new ChannelCircuitBreaker(redis, () -> 1_000_000L, writer, Duration.ofMillis(100));
            var result = breaker.markOpenAsync(42L).toFuture();
            Runnable task = queued.get(5, TimeUnit.SECONDS);

            result.get(5, TimeUnit.SECONDS);
            assertThat(breaker.isOpen(42L)).isTrue();
            task.run();
            verifyNoInteractions(values);
        } finally {
            writer.dispose();
        }
    }
}

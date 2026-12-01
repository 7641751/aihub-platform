package com.aihub.gateway.config;

import com.aihub.common.config.ChannelDescriptor;
import com.aihub.common.config.ConfigSnapshot;
import com.aihub.common.config.ConfigSnapshotCodec;
import com.aihub.common.config.ModelRouteDescriptor;
import com.aihub.gateway.admin.AdminClient;
import com.aihub.gateway.upstream.UpstreamProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@EnabledIfSystemProperty(named = "aihub.test.redis.port", matches = "[0-9]+")
class ConfigSnapshotRedisIntegrationTest {
    private static final String KEY = ConfigCache.REDIS_KEY;
    private static final GatewayConfigProperties PROPERTIES =
            new GatewayConfigProperties(Duration.ofSeconds(30), Duration.ofMinutes(10),
                    300, Duration.ofSeconds(5));
    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redis;

    @BeforeAll
    static void connect() {
        connectionFactory = new LettuceConnectionFactory(
                "127.0.0.1", Integer.getInteger("aihub.test.redis.port"));
        connectionFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(connectionFactory);
    }

    @AfterAll
    static void disconnect() {
        connectionFactory.destroy();
    }

    @BeforeEach
    void clearSnapshot() {
        redis.delete(KEY);
    }

    @Test
    void lateWriterCannotReplaceANewerSnapshotItHasNeverRead() {
        ConfigCache first = new ConfigCache(redis, PROPERTIES);
        ConfigCache second = new ConfigCache(redis, PROPERTIES);
        ConfigSnapshot latest = snapshot(9_007_199_254_740_993L);
        ConfigSnapshot stale = snapshot(9_007_199_254_740_992L);

        second.writeRedis(latest);
        assertThat(redis.expire(KEY, Duration.ofSeconds(30))).isTrue();
        first.writeRedis(stale);

        assertThat(new ConfigCache(redis, PROPERTIES).readRedis()).contains(latest);
        assertThat(redis.getExpire(KEY, TimeUnit.MILLISECONDS))
                .isPositive().isLessThanOrEqualTo(30_000L);
    }

    @Test
    void missingKeyCanBeFilledAndEqualVersionRenewsItsTtl() {
        ConfigSnapshot latest = snapshot(10L);
        ConfigCache cache = new ConfigCache(redis, PROPERTIES);
        cache.writeRedis(latest);
        assertThat(cache.readRedis()).contains(latest);
        assertThat(redis.expire(KEY, Duration.ofSeconds(30))).isTrue();

        cache.writeRedis(latest);

        assertThat(redis.getExpire(KEY, TimeUnit.MILLISECONDS))
                .isGreaterThan(30_000L).isLessThanOrEqualTo(600_000L);
    }

    @Test
    void validVersionHeaderWithCorruptBodyCanBeRepaired() {
        ConfigSnapshot candidate = snapshot(11L);
        redis.opsForValue().set(KEY, "#v1|12||0\nC|broken");

        ConfigCache cache = new ConfigCache(redis, PROPERTIES);
        cache.writeRedis(candidate);

        assertThat(cache.readRedis()).contains(candidate);
    }

    @Test
    void aWrongTypeAtTheSharedKeyCanBeReplaced() {
        redis.opsForList().rightPush(KEY, "corrupt");
        ConfigSnapshot candidate = snapshot(11L);
        ConfigCache cache = new ConfigCache(redis, PROPERTIES);

        cache.writeRedis(candidate);

        assertThat(cache.readRedis()).contains(candidate);
    }

    @Test
    void repairKeepsTheSnapshotWrittenAfterTheCorruptValueWasObserved() {
        String corrupt = "#v1|12||0\nC|broken";
        String replacement = ConfigSnapshotCodec.encode(snapshot(11L));
        String winner = ConfigSnapshotCodec.encode(snapshot(13L));
        redis.opsForValue().set(KEY, corrupt);
        String observed = redis.execute(ConfigSnapshotRedisScripts.WRITE_IF_NOT_OLDER,
                List.of(KEY), "11", replacement, "600000");
        assertThat(observed).isEqualTo(corrupt);
        redis.opsForValue().set(KEY, winner);

        assertThat(redis.execute(ConfigSnapshotRedisScripts.REPLACE_CORRUPT,
                List.of(KEY), observed, replacement, "600000")).isZero();
        assertThat(redis.opsForValue().get(KEY)).isEqualTo(winner);
    }

    @Test
    void comparesNegativeVersionsAtTheLongBoundary() {
        ConfigSnapshot latest = snapshot(Long.MIN_VALUE + 1);
        new ConfigCache(redis, PROPERTIES).writeRedis(latest);

        new ConfigCache(redis, PROPERTIES).writeRedis(snapshot(Long.MIN_VALUE));

        assertThat(new ConfigCache(redis, PROPERTIES).readRedis()).contains(latest);
    }

    @Test
    void protectsStoredVersionsWithAnExplicitSignAndLeadingZeroes() {
        ConfigSnapshot latest = snapshot(12L);
        String encoded = ConfigSnapshotCodec.encode(latest).replaceFirst("^#v1\\|12\\|", "#v1|+00012|");
        assertThat(ConfigSnapshotCodec.decode(encoded)).isEqualTo(latest);
        redis.opsForValue().set(KEY, encoded);

        new ConfigCache(redis, PROPERTIES).writeRedis(snapshot(11L));

        assertThat(redis.opsForValue().get(KEY)).isEqualTo(encoded);
    }

    @Test
    void comparesThroughTheCodecWhenTheStoredHeaderUsesNonAsciiDigits() {
        ConfigSnapshot latest = snapshot(12L);
        String encoded = ConfigSnapshotCodec.encode(latest).replaceFirst("^#v1\\|12\\|", "#v1|١٢|");
        assertThat(ConfigSnapshotCodec.decode(encoded)).isEqualTo(latest);
        redis.opsForValue().set(KEY, encoded);

        var cache = new ConfigCache(redis, PROPERTIES);
        cache.writeRedis(snapshot(11L));
        assertThat(redis.opsForValue().get(KEY)).isEqualTo(encoded);

        cache.writeRedis(latest);
        assertThat(redis.opsForValue().get(KEY)).isEqualTo(ConfigSnapshotCodec.encode(latest));
    }

    @Test
    void coldGatewayReadsTheNewerVersionAfterAnOlderAdminReplyArrivesLate() throws Exception {
        var oldAdmin = mock(AdminClient.class);
        var newAdmin = mock(AdminClient.class);
        var coldAdmin = mock(AdminClient.class);
        var requested = new CompletableFuture<Void>();
        var releaseOldReply = new CompletableFuture<Optional<ConfigSnapshot>>();
        ConfigSnapshot stale = snapshot(9L);
        ConfigSnapshot latest = snapshot(10L);
        when(oldAdmin.configSnapshot()).thenReturn(Mono.defer(() -> {
            requested.complete(null);
            return Mono.fromFuture(releaseOldReply);
        }));
        when(newAdmin.configSnapshot()).thenReturn(Mono.just(Optional.of(latest)));

        var meters = new SimpleMeterRegistry();
        try {
            var upstream = new UpstreamProperties("http://127.0.0.1:1", null, "m");
            var first = new ConfigClient(new ConfigCache(redis, PROPERTIES), oldAdmin, upstream, PROPERTIES, meters);
            var second = new ConfigClient(new ConfigCache(redis, PROPERTIES), newAdmin, upstream, PROPERTIES, meters);
            var cold = new ConfigClient(new ConfigCache(redis, PROPERTIES), coldAdmin, upstream, PROPERTIES, meters);
            var oldResult = first.refresh().toFuture();
            try {
                requested.get(5, TimeUnit.SECONDS);
                assertThat(second.refresh().block(Duration.ofSeconds(5))).isEqualTo(latest);
                releaseOldReply.complete(Optional.of(stale));
                assertThat(oldResult.get(5, TimeUnit.SECONDS)).isEqualTo(stale);

                assertThat(cold.current()).isEqualTo(latest);
                verifyNoInteractions(coldAdmin);
            } finally {
                oldResult.cancel(true);
            }
        } finally {
            meters.close();
        }
    }

    private static ConfigSnapshot snapshot(long version) {
        ChannelDescriptor channel = new ChannelDescriptor(1L, "channel",
                "https://channel.example.com", "v1:QUJD", 1, 60_000, "ACTIVE", 100, 0);
        ModelRouteDescriptor route = new ModelRouteDescriptor("m", 1L, 100, 0, "ACTIVE");
        return new ConfigSnapshot(version, 0L, List.of(channel), List.of(route), List.of(), "m");
    }
}

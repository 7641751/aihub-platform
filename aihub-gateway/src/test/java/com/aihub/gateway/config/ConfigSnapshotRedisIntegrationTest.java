package com.aihub.gateway.config;

import com.aihub.common.config.ChannelDescriptor;
import com.aihub.common.config.ConfigInvalidateCodec;
import com.aihub.common.config.ConfigInvalidateMessage;
import com.aihub.common.config.ConfigInvalidateTopology;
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
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@EnabledIfSystemProperty(named = "aihub.test.redis.port", matches = "[0-9]+")
class ConfigSnapshotRedisIntegrationTest {
    private static final String KEY = ConfigCache.REDIS_KEY;
    private static final String FLOOR = "{aihub:config:snapshot}:invalidated-version";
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
        redis.delete(List.of(KEY, FLOOR));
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
                ConfigCache.REDIS_KEYS, "11", replacement, "600000");
        assertThat(observed).isEqualTo(corrupt);
        redis.opsForValue().set(KEY, winner);

        assertThat(redis.execute(ConfigSnapshotRedisScripts.REPLACE_CORRUPT,
                ConfigCache.REDIS_KEYS, observed, replacement, "600000", "11")).isZero();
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

    @Test
    void lateWriterCannotRefillAfterAnotherGatewayInvalidatesTheSnapshot() {
        ConfigCache invalidator = new ConfigCache(redis, PROPERTIES);
        ConfigCache lateWriter = new ConfigCache(redis, PROPERTIES);
        ConfigCache coldReader = new ConfigCache(redis, PROPERTIES);
        ConfigSnapshot stale = snapshot(9_007_199_254_740_992L);
        ConfigSnapshot latest = snapshot(9_007_199_254_740_993L);

        invalidator.writeRedis(stale);
        invalidator.invalidateAllCaches(latest.version());
        assertThat(coldReader.readRedis()).isEmpty();
        lateWriter.writeRedis(stale);

        assertThat(coldReader.readRedis()).isEmpty();
        assertThat(lateWriter.redisAvailable()).isTrue();
        lateWriter.writeRedis(latest);
        assertThat(coldReader.readRedis()).contains(latest);
    }

    @Test
    void outOfOrderAndDuplicateInvalidationsKeepTheCurrentSnapshotAndBothTtls() {
        ConfigCache writer = new ConfigCache(redis, PROPERTIES);
        ConfigCache subscriber = new ConfigCache(redis, PROPERTIES);
        ConfigSnapshot latest = snapshot(12L);
        writer.writeRedis(latest);
        assertThat(redis.expire(KEY, Duration.ofSeconds(30))).isTrue();

        subscriber.invalidateAllCaches(12L);
        assertThat(writer.readRedis()).contains(latest);
        assertThat(redis.expire(FLOOR, Duration.ofSeconds(30))).isTrue();

        subscriber.invalidateAllCaches(11L);
        subscriber.invalidateAllCaches(12L);

        assertThat(redis.opsForValue().get(FLOOR)).isEqualTo("12");
        assertThat(writer.readRedis()).contains(latest);
        assertThat(redis.getExpire(KEY, TimeUnit.MILLISECONDS))
                .isPositive().isLessThanOrEqualTo(30_000L);
        assertThat(redis.getExpire(FLOOR, TimeUnit.MILLISECONDS))
                .isPositive().isLessThanOrEqualTo(30_000L);
    }

    @Test
    void repairRechecksInvalidationEvenIfTheOriginalValueStillMatches() {
        String corrupt = "#v1|14||0\nC|broken";
        String candidate = ConfigSnapshotCodec.encode(snapshot(12L));
        redis.opsForValue().set(KEY, corrupt);
        String observed = redis.execute(ConfigSnapshotRedisScripts.WRITE_IF_NOT_OLDER,
                ConfigCache.REDIS_KEYS, "12", candidate, "600000");
        assertThat(observed).isEqualTo(corrupt);

        new ConfigCache(redis, PROPERTIES).invalidateAllCaches(13L);

        assertThat(redis.opsForValue().get(KEY)).isEqualTo(corrupt);
        assertThat(redis.execute(ConfigSnapshotRedisScripts.REPLACE_CORRUPT,
                ConfigCache.REDIS_KEYS, observed, candidate, "600000", "12")).isZero();
        assertThat(redis.opsForValue().get(KEY)).isEqualTo(corrupt);
        ConfigSnapshot valid = snapshot(13L);
        ConfigCache retry = new ConfigCache(redis, PROPERTIES);
        retry.writeRedis(valid);
        assertThat(retry.readRedis()).contains(valid);
    }

    @Test
    void pubSubInvalidationProtectsAgainstAWriterWithSubscriptionDisabled() throws Exception {
        var oldAdmin = mock(AdminClient.class);
        var newAdmin = mock(AdminClient.class);
        var oldReply = new CompletableFuture<Optional<ConfigSnapshot>>();
        var requested = new CompletableFuture<Void>();
        ConfigSnapshot stale = snapshot(11L);
        ConfigSnapshot latest = snapshot(12L);
        when(oldAdmin.configSnapshot()).thenReturn(Mono.defer(() -> {
            requested.complete(null);
            return Mono.fromFuture(oldReply);
        }));
        when(newAdmin.configSnapshot()).thenReturn(Mono.just(Optional.of(latest)));

        var meters = new SimpleMeterRegistry();
        var upstream = new UpstreamProperties("http://127.0.0.1:1", null, "m");
        var lateWriter = new ConfigClient(new ConfigCache(redis, PROPERTIES), oldAdmin, upstream, PROPERTIES, meters);
        var subscriberCache = new ConfigCache(redis, PROPERTIES);
        var subscriberClient = new ConfigClient(subscriberCache, newAdmin, upstream, PROPERTIES, meters);
        var received = new LinkedBlockingQueue<Long>();
        var subscriber = new ConfigSubscriber(subscriberClient) {
            @Override
            public void onMessage(Message message, byte[] pattern) {
                super.onMessage(message, pattern);
                received.add(ConfigInvalidateCodec.decode(new String(message.getBody(), UTF_8)).version());
            }
        };
        try (var unsubscribed = subscriptionContext(false, new ConfigSubscriber(lateWriter));
             var subscribed = subscriptionContext(true, subscriber)) {
            assertThat(unsubscribed.getBeansOfType(RedisMessageListenerContainer.class)).isEmpty();
            assertThat(subscribed.getBean(RedisMessageListenerContainer.class).isListening()).isTrue();
            var inFlight = lateWriter.refresh().toFuture();
            try {
                requested.get(5, TimeUnit.SECONDS);
                subscriberCache.writeRedis(stale);
                publishInvalidation(12L);
                assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo(12L);
                assertThat(redis.hasKey(KEY)).isFalse();

                oldReply.complete(Optional.of(stale));
                assertThat(inFlight.get(5, TimeUnit.SECONDS)).isEqualTo(stale);
                assertThat(redis.hasKey(KEY)).isFalse();

                assertThat(subscriberClient.refresh().block(Duration.ofSeconds(5))).isEqualTo(latest);
                RedisScript<Long> expireTime = RedisScript.of("return redis.call('PEXPIRETIME', KEYS[1])", Long.class);
                Long expiresAt = redis.execute(expireTime, List.of(KEY));
                assertThat(expiresAt).isPositive();
                publishInvalidation(11L);
                assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo(11L);
                assertThat(new ConfigCache(redis, PROPERTIES).readRedis()).contains(latest);
                assertThat(redis.execute(expireTime, List.of(KEY))).isEqualTo(expiresAt);
            } finally {
                inFlight.cancel(true);
            }
        } finally {
            meters.close();
        }
    }

    private static AnnotationConfigApplicationContext subscriptionContext(boolean enabled, ConfigSubscriber subscriber) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource(
                "subscription-test", Map.of("aihub.config.invalidate-subscription", Boolean.toString(enabled))));
        if (enabled) {
            context.registerBean(LettuceConnectionFactory.class, () -> new LettuceConnectionFactory(
                    "127.0.0.1", Integer.getInteger("aihub.test.redis.port")));
        }
        context.registerBean(ConfigSubscriber.class, () -> subscriber);
        context.register(ConfigInvalidateSubscriptionConfig.class);
        context.refresh();
        return context;
    }

    private static void publishInvalidation(long version) {
        String payload = ConfigInvalidateCodec.encode(new ConfigInvalidateMessage(version, "channel.update"));
        assertThat(redis.convertAndSend(ConfigInvalidateTopology.CHANNEL, payload)).isEqualTo(1L);
    }

    private static ConfigSnapshot snapshot(long version) {
        ChannelDescriptor channel = new ChannelDescriptor(1L, "channel",
                "https://channel.example.com", "v1:QUJD", 1, 60_000, "ACTIVE", 100, 0);
        ModelRouteDescriptor route = new ModelRouteDescriptor("m", 1L, 100, 0, "ACTIVE");
        return new ConfigSnapshot(version, 0L, List.of(channel), List.of(route), List.of(), "m");
    }
}

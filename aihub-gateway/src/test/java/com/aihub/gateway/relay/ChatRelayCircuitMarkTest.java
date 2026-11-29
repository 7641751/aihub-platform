package com.aihub.gateway.relay;

import com.aihub.common.config.ChannelDescriptor;
import com.aihub.common.meter.MeteringEvent;
import com.aihub.gateway.config.ConfigClient;
import com.aihub.gateway.meter.MeteringProperties;
import com.aihub.gateway.meter.MeteringPublisher;
import com.aihub.gateway.quota.QuotaCorrector;
import com.aihub.gateway.route.ChannelCircuitBreaker;
import com.aihub.gateway.route.RouteResolver;
import com.aihub.gateway.upstream.UpstreamClientFactory;
import com.aihub.gateway.upstream.UpstreamProperties;
import io.netty.buffer.PooledByteBufAllocator;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.http.server.HttpServer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ChatRelayCircuitMarkTest {

    private static final String MODEL = "circuit-test-model";
    private static final String REQUEST = "{\"model\":\"" + MODEL + "\",\"stream\":false}";
    private static final String LIMITED = "{\"error\":{\"message\":\"rate limited\"}}\n";
    private static final ChannelDescriptor PRIMARY = channel(41L);
    private static final ChannelDescriptor BACKUP = channel(42L);

    private final ChannelCircuitBreaker breaker = mock(ChannelCircuitBreaker.class);
    private final UpstreamClientFactory clients = mock(UpstreamClientFactory.class);
    private final MeteringPublisher metering = mock(MeteringPublisher.class);
    private final QuotaCorrector quota = mock(QuotaCorrector.class);
    private final Sinks.Empty<Void> mark = Sinks.empty();
    private final CompletableFuture<Void> markStarted = new CompletableFuture<>();

    @Test
    void waitsForMarkAndDrainingBeforeTryingTheBackup() throws Exception {
        var firstDrained = new AtomicBoolean();
        when(clients.forChannel(PRIMARY, false)).thenReturn(client(ClientResponse
                .create(HttpStatus.TOO_MANY_REQUESTS)
                .body(body(LIMITED).doOnComplete(() -> firstDrained.set(true)))
                .build()));
        when(clients.forChannel(BACKUP, false)).thenReturn(WebClient.builder()
                .exchangeFunction(request -> {
                    assertThat(firstDrained.get()).isTrue();
                    return Mono.just(ClientResponse.create(HttpStatus.OK).body("{\"ok\":true}").build());
                })
                .build());

        var exchange = exchange();
        try {
            var response = controller(List.of(PRIMARY, BACKUP)).chatCompletions(REQUEST, exchange).toFuture();
            await(markStarted);
            assertThat(firstDrained.get()).isFalse();
            verify(clients, never()).forChannel(BACKUP, false);
            assertThat(response.isDone()).isFalse();

            mark.tryEmitEmpty();
            await(response);
            verify(clients).forChannel(BACKUP, false);
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        } finally {
            mark.tryEmitEmpty();
        }
    }

    @Test
    void preservesTheLast429AfterTheMarkIsReady() throws Exception {
        when(clients.forChannel(PRIMARY, false)).thenReturn(client(limited(body(LIMITED))));
        var exchange = exchange();
        try {
            var response = controller(List.of(PRIMARY)).chatCompletions(REQUEST, exchange).toFuture();
            await(markStarted);
            assertThat(exchange.getResponse().isCommitted()).isFalse();

            mark.tryEmitEmpty();
            await(response);
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            assertThat(exchange.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("7");
            assertThat(exchange.getResponse().getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
            assertThat(exchange.getResponse().getBodyAsString().block(Duration.ofSeconds(5))).isEqualTo(LIMITED);
        } finally {
            mark.tryEmitEmpty();
        }
    }

    @Test
    void cancellationWhileWaitingReleasesThePooledBodyAndSettlesOnce() throws Exception {
        var allocator = PooledByteBufAllocator.DEFAULT;
        var bytes = allocator.buffer().writeBytes(LIMITED.getBytes(StandardCharsets.UTF_8));
        var pooled = new NettyDataBufferFactory(allocator).wrap(bytes);
        var released = new CompletableFuture<Integer>();
        var corrected = new CompletableFuture<MeteringEvent>();
        doAnswer(call -> {
            corrected.complete(call.getArgument(0));
            return null;
        }).when(quota).correct(any(MeteringEvent.class));

        when(clients.forChannel(PRIMARY, false)).thenReturn(client(limited(
                Flux.<DataBuffer>just(pooled).doFinally(signal -> released.complete(bytes.refCnt())))));
        var exchange = exchange();
        try {
            var response = controller(List.of(PRIMARY, BACKUP)).chatCompletions(REQUEST, exchange).toFuture();
            await(markStarted);
            assertThat(response.cancel(true)).isTrue();

            assertThat(await(released)).isZero();
            var event = await(corrected);
            assertThat(event.status()).isEqualTo(MeteringEvent.STATUS_CANCELLED);
            verify(metering).publish(same(event));
            verify(quota).correct(same(event));
            verifyNoMoreInteractions(metering, quota);
            verify(clients, never()).forChannel(BACKUP, false);
            assertThat(exchange.getResponse().isCommitted()).isFalse();
        } finally {
            mark.tryEmitEmpty();
            DataBufferUtils.release(pooled);
        }
    }

    @Test
    void cancellationAfterBodySubscriptionDoesNotSubscribeToItAgain() throws Exception {
        var started = new CompletableFuture<Void>();
        var cancelled = new CompletableFuture<Void>();
        var subscriptions = new AtomicInteger();
        Flux<DataBuffer> source = Flux.defer(() -> {
            subscriptions.incrementAndGet();
            started.complete(null);
            return Flux.<DataBuffer>never().doOnCancel(() -> cancelled.complete(null));
        });
        when(clients.forChannel(PRIMARY, false)).thenReturn(client(limited(source)));
        var exchange = exchange();
        exchange.getResponse().setWriteHandler(Flux::then);

        var response = controller(List.of(PRIMARY)).chatCompletions(REQUEST, exchange).toFuture();
        try {
            await(markStarted);
            mark.tryEmitEmpty();
            await(started);
            assertThat(response.cancel(true)).isTrue();

            await(cancelled);
            assertThat(subscriptions.get()).isEqualTo(1);
        } finally {
            mark.tryEmitEmpty();
            response.cancel(true);
        }
    }

    @Test
    void cancellationWhileWaitingClosesAnUpstreamThatNeverFinishesThe429() throws Exception {
        var upstreamClosed = new CompletableFuture<Void>();
        var server = HttpServer.create().host("127.0.0.1").port(0)
                .handle((request, response) -> response.status(429).chunkedTransfer(true)
                        .withConnection(connection -> connection.onDispose(() -> upstreamClosed.complete(null)))
                        .sendHeaders().then().then(Mono.never()))
                .bindNow(Duration.ofSeconds(5));
        try {
            String upstreamUrl = "http://127.0.0.1:" + server.port();
            var channel = channel(PRIMARY.id(), upstreamUrl);
            var realClients = new UpstreamClientFactory(new UpstreamProperties(upstreamUrl, null, MODEL));
            when(clients.forChannel(channel, true)).thenReturn(realClients.forChannel(channel, true));
            String streaming = "{\"model\":\"" + MODEL + "\",\"stream\":true}";
            var response = controller(List.of(channel))
                    .chatCompletions(streaming, exchange()).toFuture();

            await(markStarted);
            assertThat(response.cancel(true)).isTrue();

            await(upstreamClosed);
        } finally {
            mark.tryEmitEmpty();
            server.disposeNow();
        }
    }

    private ChatRelayController controller(List<ChannelDescriptor> candidates) {
        var routes = mock(RouteResolver.class);
        when(routes.candidates(MODEL)).thenReturn(candidates);
        var keys = mock(ChannelKeyDecryptor.class);
        when(keys.canServe(any())).thenReturn(true);
        when(keys.upstreamKey(any())).thenReturn(Optional.of(""));
        when(breaker.markOpenAsync(PRIMARY.id())).thenReturn(Mono.defer(() -> {
            markStarted.complete(null);
            return mark.asMono();
        }));
        var props = new MeteringProperties(false, 65536, 100, 10,
                30_000L, 5_000L, 5_000L, "unused-spool-dir");
        return new ChatRelayController(clients, mock(ConfigClient.class), routes, breaker,
                keys, metering, props, quota);
    }

    private static ClientResponse limited(Flux<DataBuffer> body) {
        return ClientResponse.create(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, "7")
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body(body)
                .build();
    }

    private static WebClient client(ClientResponse response) {
        return WebClient.builder().exchangeFunction(request -> Mono.just(response)).build();
    }

    private static Flux<DataBuffer> body(String content) {
        return Flux.defer(() -> Flux.just(DefaultDataBufferFactory.sharedInstance
                .wrap(content.getBytes(StandardCharsets.UTF_8))));
    }

    private static ChannelDescriptor channel(long id) {
        return channel(id, "http://127.0.0.1:1");
    }

    private static ChannelDescriptor channel(long id, String baseUrl) {
        return new ChannelDescriptor(id, "channel-" + id, baseUrl,
                null, 1, 5_000, ChannelDescriptor.STATUS_ACTIVE, 1, 0);
    }

    private static MockServerWebExchange exchange() {
        return MockServerWebExchange.from(MockServerHttpRequest
                .post(ChatRelayController.CHAT_COMPLETIONS_PATH).body(REQUEST));
    }

    private static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(5, TimeUnit.SECONDS);
    }
}

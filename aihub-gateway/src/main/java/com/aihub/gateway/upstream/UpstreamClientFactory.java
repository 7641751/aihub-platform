package com.aihub.gateway.upstream;

import com.aihub.common.config.ChannelDescriptor;
import io.netty.channel.ChannelOption;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按渠道构造 {@link WebClient}。渠道之间只有两件事不同：base-url 与超时 —— 密钥由控制器
 * <b>逐请求</b>注入（一个客户端实例可能被多个渠道复用，把密钥挂在客户端上必然串号）。
 *
 * <p><b>流式与非流式是两个客户端</b>：
 * <ul>
 *   <li>非流式：{@code responseTimeout = channel.timeout_ms}（这是 {@code timeout_ms} 列第一次真正生效）；</li>
 *   <li>流式：<b>不设响应超时</b>。SSE 可以合法地跑几十分钟，响应级超时会在长回答中途把流掐断 ——
 *       M1/M2 的全局客户端设了 120 秒，M3 顺手把这个隐患修掉（连接超时仍然保留 5 秒）。</li>
 * </ul>
 *
 * <p>缓存键是 {@code (baseUrl, timeoutMs, streaming)}：<b>不是 channelId</b>。渠道改了 base-url 或超时后
 * 应当立刻用新参数（否则一次配置变更要等重启才生效，与「配置热生效」的目标相反）。
 */
public class UpstreamClientFactory {

    private static final int CONNECT_TIMEOUT_MILLIS = 5_000;

    private final UpstreamProperties legacyProperties;
    private final Map<String, WebClient> clients = new ConcurrentHashMap<>();

    public UpstreamClientFactory(UpstreamProperties legacyProperties) {
        this.legacyProperties = legacyProperties;
    }

    /** 渠道专用客户端。<b>不设默认 Authorization</b>（由控制器按本次渠道注入）。 */
    public WebClient forChannel(ChannelDescriptor channel, boolean streaming) {
        String key = "channel|" + channel.baseUrl() + "|" + channel.timeoutMs() + "|" + streaming;
        return clients.computeIfAbsent(key, ignored -> build(channel.baseUrl(),
                streaming ? null : Duration.ofMillis(Math.max(channel.timeoutMs(), 1)), null));
    }

    /**
     * M1 形状的遗留客户端：带 {@code aihub.upstream.api-key} 的默认 Authorization。
     *
     * <p><b>它没有生产调用方，只为测试而留</b>（本轮评审修正了这里一条过时的理由）：M3 起控制器一律走
     * {@link #forChannel(ChannelDescriptor, boolean)} 并<b>逐请求</b>注入密钥，遗留兜底路径也一样 ——
     * 它把哨兵渠道 `LegacyChannel` 交给 {@code forChannel}，密钥同样来自
     * {@code aihub.upstream.api-key}。因此「删掉本方法会让冷启动兜底丢掉上游密钥」是<b>错的</b>；
     * 真正还需要它的是那些按 M1 形状断言默认 Authorization 头的既有测试
     * （{@code UpstreamClientFactoryTest} / {@code BlankMasterKeyStartupTest} 等）。同理，
     * {@code UpstreamClientConfig} 在 M3 已不再把它的产物注册成 {@code WebClient} bean。
     *
     * <p>保留而不是删除的理由只有「测试仍在使用」这一条；新代码不要调用它 —— 想按渠道带密钥就用
     * {@link #forChannel(ChannelDescriptor, boolean)}。
     *
     * <p><b>缓存键里放的是密钥的摘要，不是明文</b>：这张 map 的生存期与进程同长，把
     * {@code aihub.upstream.api-key} 的原文镶进 key 等于让一次 heap dump 就能捞出上游密钥
     * （它不进日志，但仍然留在内存里）。摘要保留了「不同密钥 → 不同客户端」这条语义，
     * 而发给上游的 {@code Authorization} 头照样是原文 —— 缓存身份与传输凭据是两件事。
     *
     * @deprecated 只为既有测试保留（无生产调用方）。新代码请用
     *             {@link #forChannel(ChannelDescriptor, boolean)} 并逐请求注入密钥。
     */
    @Deprecated(forRemoval = false)
    public WebClient legacy() {
        String key = "legacy|" + legacyProperties.baseUrl() + "|" + apiKeyDigest(legacyProperties.apiKey());
        return clients.computeIfAbsent(key, ignored -> build(legacyProperties.baseUrl(),
                Duration.ofSeconds(120), legacyProperties.apiKey()));
    }

    /**
     * 密钥摘要（十六进制 SHA-256），空密钥用一个明确的哨兵。
     * <p>{@link MessageDigest} 不是线程安全的，因此每次调用新建一个实例（这不在请求路径上：
     * 只发生在缓存 miss 时）。
     */
    private static String apiKeyDigest(String apiKey) {
        if (!StringUtils.hasText(apiKey)) {
            return "no-key";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(apiKey.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必须实现的算法，走不到这里；兜底不把明文放回 key。
            return "unhashed";
        }
    }

    /** 已缓存客户端的键（测试与巡检用）。<b>不含任何明文密钥</b> —— 这正是本类要守的性质。 */
    public Set<String> cachedClientKeys() {
        return Set.copyOf(clients.keySet());
    }

    public int cachedClients() {
        return clients.size();
    }

    private static WebClient build(String baseUrl, Duration responseTimeout, String defaultApiKey) {
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MILLIS);
        if (responseTimeout != null) {
            httpClient = httpClient.responseTimeout(responseTimeout);
        }
        WebClient.Builder builder = WebClient.builder()
                .baseUrl(baseUrl)
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                // 交付响应头前结束头部订阅，避免中继取消时由连接器抢先读取响应体。
                .filter((request, next) -> next.exchange(request).delayUntil(response -> Mono.empty()));
        if (StringUtils.hasText(defaultApiKey)) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + defaultApiKey);
        }
        return builder.build();
    }
}

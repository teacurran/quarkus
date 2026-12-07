package io.quarkus.micrometer.deployment.binder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URL;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.micrometer.test.Util;
import io.quarkus.test.QuarkusExtensionTest;
import io.quarkus.test.common.http.TestHTTPResource;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.GoAway;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;

/**
 * An HTTP/2 stream that is reset, or whose connection drops, before the response ends must be recorded
 * as a reset without disturbing the connection or the stream's own close handling.
 */
class Http2StreamResetTest {
    @RegisterExtension
    static final QuarkusExtensionTest config = new QuarkusExtensionTest()
            .withConfigurationResource("test-logging.properties")
            .overrideConfigKey("quarkus.otel.enabled", "false")
            .overrideConfigKey("quarkus.micrometer.binder-enabled-default", "false")
            .overrideConfigKey("quarkus.micrometer.binder.http-server.enabled", "true")
            .overrideConfigKey("quarkus.micrometer.binder.vertx.enabled", "true")
            .overrideConfigKey("quarkus.redis.devservices.enabled", "false")
            .withApplicationRoot((jar) -> jar
                    .addClasses(Util.class, Routes.class));

    @Inject
    MeterRegistry registry;

    @Inject
    Vertx vertx;

    @Inject
    Routes routes;

    @TestHTTPResource
    URL url;

    private HttpClient client;

    @BeforeEach
    void createClient() {
        routes.reset();
        HttpClientOptions options = new HttpClientOptions()
                .setProtocolVersion(HttpVersion.HTTP_2)
                .setHttp2ClearTextUpgrade(false)
                .setDefaultHost(url.getHost())
                .setDefaultPort(url.getPort());
        // one connection, so every stream of a test shares it
        client = vertx.createHttpClient(options, new PoolOptions().setHttp2MaxSize(1));
    }

    @AfterEach
    void closeClient() throws Exception {
        client.close().await(5, TimeUnit.SECONDS);
    }

    @Test
    void aStreamResetByTheClientIsRecordedAndTheConnectionSurvives() throws Exception {
        HttpClientRequest hanging = client.request(HttpMethod.GET, "/hang/reset").await(5, TimeUnit.SECONDS);
        HttpConnection connection = hanging.connection();
        AtomicReference<GoAway> goAway = new AtomicReference<>();
        connection.goAwayHandler(goAway::set);
        hanging.send();
        routes.entered.get(5, TimeUnit.SECONDS);

        hanging.reset(); // RST_STREAM CANCEL

        HttpClientRequest next = client.request(HttpMethod.GET, "/ok").await(5, TimeUnit.SECONDS);
        HttpClientResponse response = next.send().await(5, TimeUnit.SECONDS);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(next.connection()).isSameAs(connection);
        assertThat(goAway.get()).as("the server must not send GOAWAY").isNull();

        assertThat(routes.closed.get(5, TimeUnit.SECONDS)).isTrue();
        assertResetRecordedOnce("/hang/reset");
    }

    @Test
    void aStreamWhoseConnectionDropsIsClosedAndRecorded() throws Exception {
        HttpClientRequest hanging = client.request(HttpMethod.GET, "/hang/drop").await(5, TimeUnit.SECONDS);
        hanging.send();
        routes.entered.get(5, TimeUnit.SECONDS);

        hanging.connection().close();

        assertThat(routes.closed.get(5, TimeUnit.SECONDS)).isTrue();
        assertResetRecordedOnce("/hang/drop");
    }

    private void assertResetRecordedOnce(String uri) {
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(registry.find("http.server.requests").tag("uri", uri).tag("status", "RESET")
                    .tag("method", "GET").timers())
                    .as(Util.foundServerRequests(registry, "The reset stream should be recorded."))
                    .hasSize(1);
            assertThat(registry.get("http.server.active.requests").gauge().value()).isZero();
        });
        assertThat(registry.get("http.server.requests").tag("uri", uri).tag("status", "RESET").timer().count())
                .as("a reset stream is one request").isEqualTo(1);
    }

    @Singleton
    public static class Routes {
        volatile CompletableFuture<Void> entered;
        volatile CompletableFuture<Boolean> closed;

        void reset() {
            entered = new CompletableFuture<>();
            closed = new CompletableFuture<>();
        }

        void register(@Observes Router router) {
            // never answers, so the stream is still open when the client resets it or goes away
            Handler<RoutingContext> hang = rc -> {
                rc.response().closeHandler(v -> closed.complete(true));
                entered.complete(null);
            };
            router.get("/hang/reset").handler(hang);
            router.get("/hang/drop").handler(hang);
            router.get("/ok").handler(rc -> rc.response().end("ok"));
        }
    }
}

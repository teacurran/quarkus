package org.acme;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URL;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.inject.Inject;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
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

/**
 * On Quarkus 4.0.1 both tests fail: an HTTP/2 stream reset makes VertxHttpServerMetrics.requestReset throw a
 * NullPointerException, which Netty turns into GOAWAY(INTERNAL_ERROR) for the whole connection, and on a
 * dropped connection the same exception stops Vert.x before it runs the stream's close handler.
 */
@QuarkusTest
class Http2StreamResetTest {

    @Inject
    MeterRegistry registry;

    @Inject
    Vertx vertx;

    @Inject
    Routes routes;

    @TestHTTPResource
    URL url;

    HttpClient client;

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
        HttpClientRequest hanging = client.request(HttpMethod.GET, "/hang").await(5, TimeUnit.SECONDS);
        HttpConnection connection = hanging.connection();
        AtomicReference<GoAway> goAway = new AtomicReference<>();
        connection.goAwayHandler(goAway::set);
        hanging.send();
        routes.entered.get(5, TimeUnit.SECONDS);

        hanging.reset(); // RST_STREAM CANCEL, what a gRPC client sends when it cancels a call

        HttpClientRequest next = client.request(HttpMethod.GET, "/ok").await(5, TimeUnit.SECONDS);
        HttpClientResponse response = next.send().await(5, TimeUnit.SECONDS);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(next.connection()).isSameAs(connection);
        assertThat(goAway.get()).as("the server must not send GOAWAY").isNull();

        assertThat(routes.closed.get(5, TimeUnit.SECONDS)).isTrue();

        assertResetRecorded();
    }

    @Test
    void aStreamWhoseConnectionDropsIsClosedAndRecorded() throws Exception {
        HttpClientRequest hanging = client.request(HttpMethod.GET, "/hang").await(5, TimeUnit.SECONDS);
        hanging.send();
        routes.entered.get(5, TimeUnit.SECONDS);

        hanging.connection().close();

        assertThat(routes.closed.get(5, TimeUnit.SECONDS)).isTrue();
        assertResetRecorded();
    }

    private void assertResetRecorded() {
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(registry.find("http.server.requests").tag("uri", "/hang").tag("status", "RESET")
                    .tag("method", "GET").timers()).hasSize(1);
            assertThat(registry.get("http.server.active.requests").gauge().value()).isZero();
        });
    }
}

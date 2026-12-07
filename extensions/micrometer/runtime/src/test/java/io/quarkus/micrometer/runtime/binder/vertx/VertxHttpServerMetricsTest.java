package io.quarkus.micrometer.runtime.binder.vertx;

import java.util.Collections;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.micrometer.runtime.binder.HttpBinderConfiguration;
import io.quarkus.micrometer.runtime.export.exemplars.OpenTelemetryContextUnwrapper;
import io.quarkus.micrometer.runtime.meters.Gauges;
import io.vertx.core.Context;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerConfig;
import io.vertx.core.internal.http.HttpServerRequestInternal;
import io.vertx.core.spi.observability.HttpRequest;
import io.vertx.core.spi.observability.HttpResponse;
import io.vertx.ext.web.RoutingContext;

public class VertxHttpServerMetricsTest {

    RoutingContext routingContext;
    HttpRequestMetric requestMetric;
    HttpServerRequestInternal request;

    @BeforeEach
    public void init() {
        requestMetric = new HttpRequestMetric("/irrelevant", new LongAdder());

        routingContext = Mockito.mock(RoutingContext.class);
        request = Mockito.mock(HttpServerRequestInternal.class);

        Mockito.when(routingContext.request()).thenReturn(request);
        Mockito.when(request.metric()).thenReturn(requestMetric);
    }

    @Test
    public void testReturnPathFromHttpRequestPath() {
        HttpRequestMetric fetchedMetric = HttpRequestMetric.getRequestMetric(routingContext);
        Assertions.assertSame(requestMetric, fetchedMetric);

        // Emulate a JAX-RS or Servlet filter pre-determining the template path
        requestMetric.setTemplatePath("/item/{id}");
        Assertions.assertEquals("/item/{id}", requestMetric.applyTemplateMatching("/"));
    }

    @Test
    public void testReturnRoutedPath() {
        // Vertx route information collection, no web template, will use normalized initial value
        requestMetric.appendCurrentRoutePath("/notused");
        // Return the value passed in as parameter (no templates)
        Assertions.assertEquals("/item/abc", requestMetric.applyTemplateMatching("/item/abc"));
    }

    @Test
    public void testReturnTemplatedPathFromRoutingContext() {
        // Emulate a Vert.x Route containing templated values
        requestMetric.appendCurrentRoutePath("/item/:id");

        // Should return the templated version of the path (based on the route definition)
        Assertions.assertEquals("/item/{id}", requestMetric.applyTemplateMatching("/"));
        // Make sure conversion is cached
        Assertions.assertEquals("/item/{id}", HttpRequestMetric.vertxWebToUriTemplate.get("/item/:id"));
    }

    @Test
    public void testRequestResetWithNonInternalHttpRequest() {
        HttpRequest httpReq = Mockito.mock(HttpRequest.class);
        Mockito.when(httpReq.method()).thenReturn(HttpMethod.GET);
        Mockito.when(httpReq.uri()).thenReturn("/test");

        LongAdder activeRequests = new LongAdder();
        HttpRequestMetric metric = new HttpRequestMetric(httpReq, activeRequests);
        Assertions.assertNull(metric.request(), "request() must be null for non-internal HttpRequest");
        Assertions.assertNotNull(metric.httpRequest());

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        VertxHttpServerMetrics serverMetrics = serverMetrics(registry);

        metric.setSample(Timer.start(registry));
        metric.requestStarted();

        serverMetrics.requestReset(metric);

        Assertions.assertEquals(0, activeRequests.sum(), "activeRequests must be decremented after reset");
        Timer timer = registry.find("http.server.requests").tag("method", "GET").timer();
        Assertions.assertNotNull(timer, "timer must be recorded with method tag from httpRequest()");
        Assertions.assertEquals(1, timer.count());
    }

    @Test
    public void testRequestResetTwiceIsRecordedOnce() {
        LongAdder activeRequests = new LongAdder();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        VertxHttpServerMetrics serverMetrics = serverMetrics(registry);
        HttpRequestMetric metric = startedRequest(registry, activeRequests);

        // RST_STREAM, then the stream closing
        serverMetrics.requestReset(metric);
        serverMetrics.requestReset(metric);

        Assertions.assertEquals(0, activeRequests.sum());
        Timer timer = registry.find("http.server.requests").tag("status", "RESET").timer();
        Assertions.assertNotNull(timer);
        Assertions.assertEquals(1, timer.count(), "a reset request must be recorded once");
    }

    @Test
    public void testRequestResetAfterResponseEndIsNotRecorded() {
        LongAdder activeRequests = new LongAdder();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        VertxHttpServerMetrics serverMetrics = serverMetrics(registry);
        HttpRequestMetric metric = startedRequest(registry, activeRequests);
        HttpResponse response = Mockito.mock(HttpResponse.class);
        Mockito.when(response.statusCode()).thenReturn(200);

        serverMetrics.responseEnd(metric, response, 0);
        // the client resets the stream after the response trailers, before it ended its own side
        serverMetrics.requestReset(metric);

        Assertions.assertEquals(0, activeRequests.sum());
        Assertions.assertEquals(1, registry.find("http.server.requests").tag("status", "200").timer().count());
        Assertions.assertNull(registry.find("http.server.requests").tag("status", "RESET").timer(),
                "a request whose response ended must not also be recorded as reset");
    }

    private static HttpRequestMetric startedRequest(SimpleMeterRegistry registry, LongAdder activeRequests) {
        HttpRequest httpReq = Mockito.mock(HttpRequest.class);
        Mockito.when(httpReq.method()).thenReturn(HttpMethod.POST);
        Mockito.when(httpReq.uri()).thenReturn("/test");
        HttpRequestMetric metric = new HttpRequestMetric(httpReq, activeRequests);
        metric.setSample(Timer.start(registry));
        metric.requestStarted();
        return metric;
    }

    private static VertxHttpServerMetrics serverMetrics(SimpleMeterRegistry registry) {
        HttpBinderConfiguration config = Mockito.mock(HttpBinderConfiguration.class);
        Mockito.when(config.getHttpServerActiveRequestsName()).thenReturn("http.server.active.requests");
        Mockito.when(config.getHttpServerRequestsName()).thenReturn("http.server.requests");
        Mockito.when(config.getHttpServerWebSocketConnectionsName()).thenReturn("http.server.websocket.connections");
        Mockito.when(config.getHttpServerPushName()).thenReturn("http.server.push");
        Mockito.when(config.getServerMatchPatterns()).thenReturn(Collections.emptyMap());
        Mockito.when(config.getServerIgnorePatterns()).thenReturn(Collections.emptyList());

        OpenTelemetryContextUnwrapper unwrapper = new OpenTelemetryContextUnwrapper() {
            @Override
            public <P, R> R executeInContext(Function<P, R> fn, P param, Context ctx) {
                return fn.apply(param);
            }
        };
        return new VertxHttpServerMetrics(registry, config, unwrapper, new HttpServerConfig(), Gauges.longAdder());
    }
}

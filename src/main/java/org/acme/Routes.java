package org.acme;

import java.util.concurrent.CompletableFuture;

import jakarta.enterprise.event.Observes;
import jakarta.inject.Singleton;

import io.vertx.ext.web.Router;

@Singleton
public class Routes {
    public volatile CompletableFuture<Void> entered = new CompletableFuture<>();
    public volatile CompletableFuture<Boolean> closed = new CompletableFuture<>();

    public void reset() {
        entered = new CompletableFuture<>();
        closed = new CompletableFuture<>();
    }

    void register(@Observes Router router) {
        // Never answers, so the stream is still open when the client resets it or goes away.
        // A long-lived gRPC server stream looks the same to the HTTP layer.
        router.get("/hang").handler(rc -> {
            rc.response().closeHandler(v -> closed.complete(true));
            entered.complete(null);
        });
        router.get("/ok").handler(rc -> rc.response().end("ok"));
    }
}

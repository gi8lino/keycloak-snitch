package io.github.gi8lino.keycloak.snitch;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.keycloak.util.JsonSerialization;

/** Owns the bounded queue and HTTP client shared by listeners on this Keycloak instance. */
final class Delivery implements AutoCloseable {
    /** Header containing the delivery timestamp used for replay protection. */
    private static final String HEADER_TIMESTAMP = "X-Snitch-Timestamp";
    /** Header containing the versioned HMAC signature of the request. */
    private static final String HEADER_SIGNATURE = "X-Snitch-Signature";
    /** Identifies the first version of the request-signing protocol. */
    private static final String SIGNATURE_PREFIX = "v1=";

    /** Serializes network delivery on one shared background thread. */
    private static final int DELIVERY_WORKERS = 1;
    /** Unused idle timeout in seconds because the fixed core worker does not time out. */
    private static final long WORKER_KEEP_ALIVE_SECONDS = 0;
    /** Minimum interval in milliseconds between drop warnings during an outage. */
    private static final long WARNING_INTERVAL_MS = 1_000;
    /** Maximum seconds allowed for queued deliveries to finish before cancellation. */
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 3;
    /** Inclusive lower bound of accepted HTTP response status codes. */
    private static final int HTTP_SUCCESS_MIN = 200;
    /** Inclusive upper bound of accepted HTTP response status codes. */
    private static final int HTTP_SUCCESS_MAX = 299;
    /** Reports delivery failures without including event payloads or secrets. */
    private static final System.Logger LOG = System.getLogger("io.github.gi8lino.keycloak.snitch");

    /** Runs HTTP delivery tasks with a bounded queue and rejection instead of blocking. */
    private final ThreadPoolExecutor worker;
    /** Configured webhook destination; redirects are never followed. */
    private final URI endpoint;
    /** Shared HMAC key derived from the configured UTF-8 secret. */
    private final SecretKeySpec key;
    /** Reuses connections across deliveries for this provider factory. */
    private final HttpClient client;
    /** Maximum duration of an individual HTTP request. */
    private final Duration timeout;
    /** Wall-clock milliseconds of the last emitted warning, shared across callers. */
    private final AtomicLong lastWarning = new AtomicLong();

    /** Counts events admitted to the delivery queue. */
    private final LongAdder accepted = new LongAdder();
    /** Counts acknowledged HTTP deliveries. */
    private final LongAdder delivered = new LongAdder();
    /** Counts unsuccessful delivery attempts. */
    private final LongAdder failed = new LongAdder();
    /** Counts rejected or discarded queue entries. */
    private final LongAdder dropped = new LongAdder();

    /** Creates shared delivery resources with connection, request, and pending-queue limits. */
    Delivery(URI endpoint, String secret, Duration connect, Duration timeout, int capacity) {
        this.endpoint = endpoint;
        this.timeout = timeout;
        this.key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");

        this.client = HttpClient.newBuilder()
                .connectTimeout(connect)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        this.worker = new ThreadPoolExecutor(
                DELIVERY_WORKERS,
                DELIVERY_WORKERS,
                WORKER_KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(capacity),
                Thread.ofPlatform().daemon().name("keycloak-snitch-delivery").factory()
        );
    }

    /** Attempts to enqueue a snapshot without waiting for the receiver or queue space. */
    void offer(Payload event) {
        try {
            worker.execute(() -> send(event));
            accepted.increment();
        } catch (RejectedExecutionException full) {
            dropped.increment();
            warn(worker.isShutdown() ? "worker stopped" : "queue full");
        }
    }

    /** Attempts one signed POST on the worker and reports failures without retrying. */
    private void send(Payload event) {
        try {
            int status = responseStatus(signedRequest(event));
            if (status < HTTP_SUCCESS_MIN || status > HTTP_SUCCESS_MAX) {
                failed.increment();
                warn("receiver HTTP " + status);
            } else {
                delivered.increment();
            }
        } catch (InterruptedException interrupted) {
            failed.increment();
            Thread.currentThread().interrupt();
            warn("shutdown");
        } catch (Exception failure) {
            failed.increment();
            warn(failure.getClass().getSimpleName());
        }
    }

    /** Signs the exact serialized bytes submitted to the receiver. */
    private HttpRequest signedRequest(Payload event) throws IOException, GeneralSecurityException {
        byte[] body = JsonSerialization.writeValueAsBytes(event);
        String timestamp = Long.toString(Instant.now().getEpochSecond());

        return HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header(HEADER_TIMESTAMP, timestamp)
                .header(HEADER_SIGNATURE, signature(key, timestamp, body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
    }

    /** Waits for the complete response and cancels the exchange if the body stalls or the worker stops. */
    private int responseStatus(HttpRequest request) throws InterruptedException, ExecutionException, TimeoutException {
        // The JDK request timeout does not cover a stalled response body.
        var pending = client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        try {
            return pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS).statusCode();
        } catch (InterruptedException | TimeoutException interruptedOrTimedOut) {
            pending.cancel(true);
            throw interruptedOrTimedOut;
        }
    }

    /** Signs the delivery timestamp, a period, and the exact request bytes. */
    static String signature(SecretKeySpec key, String timestamp, byte[] body) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(key);
        mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));

        return SIGNATURE_PREFIX + HexFormat.of().formatHex(mac.doFinal(body));
    }

    /** Rate-limits drop warnings so receiver outages do not flood Keycloak logs. */
    private void warn(String reason) {
        long now = System.currentTimeMillis();
        long previous = lastWarning.get();

        if (now - previous >= WARNING_INTERVAL_MS && lastWarning.compareAndSet(previous, now)) {
            LOG.log(System.Logger.Level.WARNING, "Keycloak Snitch dropped event(s): " + reason + "; " + statistics());
        }
    }

    /** Returns per-instance delivery counters for operational diagnostics. */
    String statistics() {
        return "accepted=" + accepted.sum() +
            ", delivered=" + delivered.sum() +
            ", failed=" + failed.sum() +
            ", dropped=" + dropped.sum();
    }

    /** Stops accepting events, briefly drains the queue, and shuts down HTTP resources. */
    @Override
    public void close() {
        worker.shutdown();

        try {
            if (!worker.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                stopPendingDeliveries();
            }
        } catch (InterruptedException interrupted) {
            stopPendingDeliveries();
            Thread.currentThread().interrupt();
        } finally {
            client.shutdownNow();
            LOG.log(System.Logger.Level.INFO, "Keycloak Snitch delivery totals: " + statistics());
        }
    }

    /** Interrupts active delivery and discards queued work when graceful shutdown ends. */
    private void stopPendingDeliveries() {
        int discarded = worker.shutdownNow().size();
        if (discarded > 0) {
            dropped.add(discarded);
            warn("pending queue discarded at shutdown");
        }
    }
}

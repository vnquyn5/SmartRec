package com.example.smartrec.health;

import java.time.Duration;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/** Read-only observation that at least one Celery worker answered the bounded control query. */
@Component("workerControlHealthIndicator")
public class WorkerControlHealthIndicator implements HealthIndicator {

    private final RestTemplate restTemplate;
    private final String monitorPath;
    private final String internalToken;

    @Autowired
    public WorkerControlHealthIndicator(
            RestTemplateBuilder builder,
            @Value("${smartrec.ai-engine.base-url:http://localhost:8000}") String baseUrl,
            @Value("${smartrec.ai-engine.worker-monitor-path:/internal/monitoring/workers}") String monitorPath,
            @Value("${smartrec.ai-engine.worker-monitor-connect-timeout-ms:500}") int connectTimeoutMs,
            @Value("${smartrec.ai-engine.worker-monitor-read-timeout-ms:2000}") int readTimeoutMs,
            @Value("${smartrec.internal-token:}") String internalToken) {
        this(builder.rootUri(baseUrl)
                        .setConnectTimeout(Duration.ofMillis(clamp(connectTimeoutMs, 100, 1000)))
                        .setReadTimeout(Duration.ofMillis(clamp(readTimeoutMs, 500, 3000)))
                        .build(),
                monitorPath,
                internalToken);
    }

    WorkerControlHealthIndicator(RestTemplate restTemplate, String monitorPath, String internalToken) {
        this.restTemplate = restTemplate;
        this.monitorPath = monitorPath;
        this.internalToken = internalToken;
    }

    @Override
    public Health health() {
        if (internalToken == null || internalToken.isBlank()) {
            return unknown("Worker observation credentials are unavailable");
        }

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Internal-Token", internalToken);
        try {
            ResponseEntity<Map> response = restTemplate.exchange(
                    monitorPath,
                    HttpMethod.GET,
                    new HttpEntity<>(headers),
                    Map.class);
            Map<?, ?> body = response.getBody();
            if (response.getStatusCode().is2xxSuccessful()
                    && body != null
                    && "RESPONDING".equals(body.get("status"))
                    && "CONTROL_RESPONSE".equals(body.get("workerSignal"))
                    && body.get("respondingWorkerCount") instanceof Number count
                    && count.intValue() > 0) {
                return Health.up()
                        .withDetail("workerSignal", "CONTROL_RESPONSE")
                        .withDetail("respondingWorkerCount", count.intValue())
                        .withDetail("activeTaskCount", safeCountOrUnknown(body.get("activeTaskCount")))
                        .withDetail("reservedTaskCount", safeCountOrUnknown(body.get("reservedTaskCount")))
                        .withDetail("queueDepth", "UNKNOWN")
                        .withDetail("capacity", "UNKNOWN")
                        .build();
            }
            return unknown("No verified Celery worker control response was available");
        } catch (RestClientException exception) {
            // A timeout, auth failure or malformed response is unknown worker state, not proof of process death.
            return unknown("Celery worker control observation is unavailable");
        }
    }

    private static Object safeCountOrUnknown(Object value) {
        if (!(value instanceof Number number)) return "UNKNOWN";
        int count = number.intValue();
        return count >= 0 ? count : "UNKNOWN";
    }

    private static Health unknown(String reason) {
        return Health.unknown()
                .withDetail("workerSignal", "UNKNOWN")
                .withDetail("capacity", "UNKNOWN")
                .withDetail("queueDepth", "UNKNOWN")
                .withDetail("reason", reason)
                .build();
    }

    private static long clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }
}

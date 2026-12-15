package it.bz.sta.feedback.web;

import it.bz.sta.feedback.config.AppProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Small per-client sliding-window limit for anonymous submissions (per instance). */
@Component
public class RateLimiter {
    private final Map<String, Deque<Instant>> hits = new ConcurrentHashMap<>();
    private final AppProperties.RateLimit settings;

    public RateLimiter(AppProperties properties) {
        this.settings = properties.rateLimit();
    }

    public void check(String bucket, String client) {
        if (settings.feedbackPerWindow() <= 0) return;
        Instant now = Instant.now();
        Instant cutoff = now.minus(settings.window());
        Deque<Instant> queue = hits.computeIfAbsent(bucket + ":" + client, k -> new ArrayDeque<>());
        synchronized (queue) {
            while (!queue.isEmpty() && queue.peekFirst().isBefore(cutoff)) queue.pollFirst();
            if (queue.size() >= settings.feedbackPerWindow()) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "Too many submissions. Please try again later.");
            }
            queue.addLast(now);
        }
        if (hits.size() > 50_000) hits.entrySet().removeIf(e -> {
            synchronized (e.getValue()) { return e.getValue().isEmpty() || e.getValue().peekLast().isBefore(cutoff); }
        });
    }
}

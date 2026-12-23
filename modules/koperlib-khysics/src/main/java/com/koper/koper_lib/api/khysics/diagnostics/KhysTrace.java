package com.koper.koper_lib.api.khysics.diagnostics;

import com.google.gson.Gson;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Bounded observations shared by server, client and addon probes; recording never writes to disk. */
public final class KhysTrace {
    public enum Source { ACTION, SERVER_TICK, CLIENT_FRAME }

    public record Event(long sequence, long elapsedNanos, Source source, String phase,
                        long bodyId, String subject, Map<String, Double> values) {
        public Event {
            Objects.requireNonNull(source, "source");
            requireName(phase, "phase");
            requireName(subject, "subject");
            values = Map.copyOf(values);
            values.forEach((name, value) -> {
                requireName(name, "metric");
                if (!Double.isFinite(value)) throw new IllegalArgumentException("Non-finite metric: " + name);
            });
        }
    }

    public record Failure(String reason, Event at, List<Event> window) {
        public Failure { window = List.copyOf(window); }
    }

    public record Snapshot(String caseId, UUID session, Instant startedAt, long seed,
                           Map<String, String> environment, long emitted, long evicted,
                           List<Event> events, Failure firstFailure) {
        public Snapshot {
            environment = Map.copyOf(environment);
            events = List.copyOf(events);
        }
    }

    private static final Gson JSON = new Gson();
    private final String caseId;
    private final UUID session = UUID.randomUUID();
    private final Instant startedAt = Instant.now();
    private final long startedNanos = System.nanoTime();
    private final long seed;
    private final int capacity;
    private final Map<String, String> environment;
    private final ArrayDeque<Event> events = new ArrayDeque<>();
    private long emitted;
    private long evicted;
    private Failure firstFailure;

    public KhysTrace(String caseId, long seed, int capacity, Map<String, String> environment) {
        requireName(caseId, "caseId");
        if (capacity < 1) throw new IllegalArgumentException("Trace capacity must be positive");
        this.caseId = caseId;
        this.seed = seed;
        this.capacity = capacity;
        this.environment = Map.copyOf(environment);
    }

    /** bodyId is an exact runtime ID; use zero for a static-world subject. */
    public synchronized Event record(Source source, String phase, long bodyId, String subject,
                                     Map<String, Double> values) {
        Event event = new Event(emitted + 1, System.nanoTime() - startedNanos,
            source, phase, bodyId, subject, values);
        if (events.size() == capacity) {
            events.removeFirst();
            evicted++;
        }
        events.addLast(event);
        emitted++;
        return event;
    }

    /** Preserve the first failure and its preceding window even if later observations evict it. */
    public synchronized void fail(String reason) {
        requireName(reason, "failure reason");
        if (firstFailure == null) firstFailure = new Failure(reason, events.peekLast(), List.copyOf(events));
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(caseId, session, startedAt, seed, environment, emitted, evicted,
            List.copyOf(events), firstFailure);
    }

    /** Export one consistent snapshot. I/O errors propagate; a partial file never replaces a valid capture. */
    public void write(Path file) throws IOException {
        Snapshot snapshot = snapshot();
        Path target = file.toAbsolutePath();
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), ".khys-trace-", ".part");
        try {
            try (BufferedWriter writer = Files.newBufferedWriter(temporary)) {
                Map<String, Object> header = new LinkedHashMap<>();
                header.put("type", "header");
                header.put("format", 1);
                header.put("caseId", snapshot.caseId());
                header.put("session", snapshot.session().toString());
                header.put("startedAt", snapshot.startedAt().toString());
                header.put("seed", snapshot.seed());
                header.put("environment", snapshot.environment());
                line(writer, header);
                for (Event event : snapshot.events()) line(writer, Map.of("type", "event", "event", event));
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("type", "summary");
                summary.put("emitted", snapshot.emitted());
                summary.put("evicted", snapshot.evicted());
                summary.put("firstFailure", snapshot.firstFailure());
                line(writer, summary);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void line(BufferedWriter writer, Object value) throws IOException {
        JSON.toJson(value, writer);
        writer.newLine();
    }

    private static void requireName(String value, String kind) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + kind);
    }
}

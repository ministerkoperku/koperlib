package com.koper.koper_lib.api.khysics.diagnostics;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class KhysTraceTest {
    @TempDir Path directory;

    @Test void boundedTraceRetainsNewestEventsAndReportsMissingHistory() {
        var trace = trace(2);
        sample(trace, 4);
        sample(trace, 5);
        sample(trace, 6);
        var snapshot = trace.snapshot();
        assertEquals(3, snapshot.emitted());
        assertEquals(1, snapshot.evicted());
        assertEquals(2, snapshot.events().size());
        assertEquals(2, snapshot.events().getFirst().sequence());
        assertEquals(6, snapshot.events().getLast().values().get("offset"));
    }

    @Test void callersCannotRewriteRecordedMetricsOrProvenance() {
        var environment = new HashMap<>(Map.of("create", "6.0.9-1"));
        var metrics = new HashMap<>(Map.of("offset", 2.0));
        var trace = new KhysTrace("pulley", 42, 4, environment);
        trace.record(KhysTrace.Source.CLIENT_FRAME, "lower", 7, "grid", metrics);
        environment.put("create", "wrong");
        metrics.put("offset", 99.0);
        var snapshot = trace.snapshot();
        assertEquals("6.0.9-1", snapshot.environment().get("create"));
        assertEquals(2, snapshot.events().getFirst().values().get("offset"));
        assertThrows(UnsupportedOperationException.class, () -> snapshot.events().clear());
        assertThrows(UnsupportedOperationException.class,
            () -> snapshot.events().getFirst().values().put("offset", 8.0));
    }

    @Test void firstFailureKeepsItsWindowAfterLaterEventsEvictIt() {
        var trace = trace(2);
        sample(trace, 1);
        sample(trace, 2);
        trace.fail("unexpected bearing");
        sample(trace, 3);
        sample(trace, 4);
        trace.fail("later symptom");
        var failure = trace.snapshot().firstFailure();
        assertEquals("unexpected bearing", failure.reason());
        assertEquals(2, failure.at().sequence());
        assertEquals(1, failure.window().getFirst().sequence());
        assertEquals(2, failure.window().getLast().sequence());
        assertEquals(3, trace.snapshot().events().getFirst().sequence());
    }

    @Test void exportKeepsLongIdentitiesSeedAndEscapedProvenance() throws Exception {
        long body = (1L << 53) + 1;
        var trace = new KhysTrace("KL-97", Long.MAX_VALUE, 4,
            Map.of("profile", "owner\n\"test\""));
        trace.record(KhysTrace.Source.ACTION, "place", body, "slab", Map.of("x", 3.0));
        trace.fail("unexpected bearing");
        Path file = directory.resolve("nested/trace.jsonl");
        trace.write(file);
        var lines = Files.readAllLines(file);
        assertEquals(3, lines.size());
        var header = JsonParser.parseString(lines.getFirst()).getAsJsonObject();
        assertEquals("header", header.get("type").getAsString());
        assertEquals(1, header.get("format").getAsInt());
        assertEquals(Long.MAX_VALUE, header.get("seed").getAsLong());
        assertEquals("owner\n\"test\"", header.getAsJsonObject("environment").get("profile").getAsString());
        var event = JsonParser.parseString(lines.get(1)).getAsJsonObject().getAsJsonObject("event");
        assertEquals(body, event.get("bodyId").getAsLong());
        var summary = JsonParser.parseString(lines.getLast()).getAsJsonObject();
        assertEquals("summary", summary.get("type").getAsString());
        assertEquals("unexpected bearing", summary.getAsJsonObject("firstFailure").get("reason").getAsString());
    }

    @Test void invalidMetricsFailWithoutConsumingAnEventSequence() {
        var trace = trace(2);
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            assertThrows(IllegalArgumentException.class, () -> trace.record(
                KhysTrace.Source.SERVER_TICK, "lower", 7, "grid", Map.of("offset", invalid)));
        }
        sample(trace, 1);
        assertEquals(1, trace.snapshot().events().getFirst().sequence());
        assertThrows(IllegalArgumentException.class, () -> new KhysTrace("pulley", 1, 0, Map.of()));
    }

    @Test void sessionsHaveIndependentHistoryAndCanFailBeforeTheirFirstSample() {
        var first = trace(2);
        var second = trace(2);
        sample(first, 1);
        second.fail("client never rendered");
        assertEquals(1, first.snapshot().emitted());
        assertNull(first.snapshot().firstFailure());
        assertEquals(0, second.snapshot().emitted());
        assertNull(second.snapshot().firstFailure().at());
        assertTrue(second.snapshot().firstFailure().window().isEmpty());
        assertNotEquals(first.snapshot().session(), second.snapshot().session());
    }

    private static KhysTrace trace(int capacity) {
        return new KhysTrace("pulley", 42, capacity, Map.of("backend", "rapier"));
    }

    private static void sample(KhysTrace trace, double offset) {
        trace.record(KhysTrace.Source.SERVER_TICK, "lower", 7, "grid", Map.of("offset", offset));
    }
}

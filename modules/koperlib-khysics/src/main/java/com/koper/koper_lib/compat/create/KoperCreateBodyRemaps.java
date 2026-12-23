package com.koper.koper_lib.compat.create;

import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

final class KoperCreateBodyRemaps {
    record Binding(long body, long revision) {}
    private final Map<Long, List<Binding>> moves = new ConcurrentHashMap<>();
    private final AtomicLong revision = new AtomicLong();
    private final UUID session = UUID.randomUUID();

    void remember(long oldBody, long newBody) {
        if (oldBody > 0 && newBody > 0 && oldBody != newBody)
            moves.computeIfAbsent(oldBody, ignored -> new CopyOnWriteArrayList<>())
                    .add(new Binding(newBody, revision.incrementAndGet()));
    }

    long revision() { return revision.get(); }
    UUID session() { return session; }

    long restoredRevision(UUID savedSession, long savedRevision) {
        return session.equals(savedSession) && savedRevision >= 0 && savedRevision <= revision()
                ? savedRevision : 0;
    }

    Binding resolve(long body, long afterRevision) {
        long snapshot = revision();
        long seen = afterRevision;
        while (true) {
            Binding next = null;
            for (Binding move : moves.getOrDefault(body, List.of()))
                if (move.revision() > seen && move.revision() <= snapshot
                        && (next == null || move.revision() < next.revision())) next = move;
            if (next == null) break;
            body = next.body();
            seen = next.revision();
        }
        return new Binding(body, snapshot);
    }

    void clear() {
        moves.clear();
        revision.incrementAndGet();
    }
}

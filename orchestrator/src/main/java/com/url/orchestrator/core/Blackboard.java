package com.url.orchestrator.core;

import com.url.orchestrator.observability.Hashing;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cross-stage context. Every value carries who produced it, a version that increments only
 * when the content actually changes, and a content hash. Those three fields are what let
 * the engine detect that an upstream output changed and re-plan downstream work.
 */
public final class Blackboard {

    public record Entry(String key, String value, String producer, int version, String sha256) {
    }

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    /** @return the entry now stored; unchanged (same version) if the content is identical */
    public synchronized Entry put(String key, String value, String producer) {
        String sha = Hashing.sha256(value);
        Entry previous = entries.get(key);
        if (previous != null && previous.sha256().equals(sha)) {
            return previous;
        }
        Entry next = new Entry(key, value, producer, previous == null ? 1 : previous.version() + 1, sha);
        entries.put(key, next);
        return next;
    }

    public Entry get(String key) {
        return entries.get(key);
    }

    public String value(String key) {
        Entry e = entries.get(key);
        return e == null ? null : e.value();
    }

    /** Restores an entry verbatim (used when resuming a persisted run). */
    synchronized void restore(Entry entry) {
        entries.put(entry.key(), entry);
    }

    public Map<String, Entry> snapshot() {
        return new TreeMap<>(entries);
    }
}

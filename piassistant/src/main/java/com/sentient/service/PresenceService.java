package com.sentient.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * STRETCH §1: a minimal ambient room awareness service. Phase 1 ships the
 * browser channel only — cameras + face embeddings are deferred to a later
 * Python sidecar.
 *
 * <p>The data model is intentionally tiny: a map of {@code (deviceId, sourceTag)}
 * → {@link PresenceRecord}. The same human can appear under multiple devices
 * (phone in the kitchen, laptop in the office) and the snapshot exposes
 * everything. The voice [CMD:SET_ROOM:&lt;room&gt;] handler updates whichever
 * record the active session id maps to.
 *
 * <p>Per-master + never replicated. Other masters in a mesh may also track
 * their own presence; future Phase 2 work can stitch the two streams together
 * by emitting a small CRDT op type, but for v1 the data lives only on the
 * master the device is connected to.
 */
public final class PresenceService {

    /** Confidence we attach to a "WS open" hint vs. an explicit voice ack. */
    public static final double CONFIDENCE_BROWSER_HINT = 0.5;
    public static final double CONFIDENCE_VOICE_ACK = 0.9;

    public static final class PresenceRecord {
        public final String deviceId;
        public final String person;       // free-form name; "guest" when unknown
        public final String room;
        public final double confidence;
        public final long lastSeenMs;
        public final String source;       // "browser" | "voice" | "manual"

        public PresenceRecord(String deviceId, String person, String room,
                              double confidence, long lastSeenMs, String source) {
            this.deviceId = deviceId;
            this.person = person == null ? "" : person;
            this.room = room == null ? "" : room;
            this.confidence = confidence;
            this.lastSeenMs = lastSeenMs;
            this.source = source == null ? "browser" : source;
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("deviceId", deviceId);
            o.addProperty("person", person);
            o.addProperty("room", room);
            o.addProperty("confidence", confidence);
            o.addProperty("lastSeenMs", lastSeenMs);
            o.addProperty("source", source);
            return o;
        }
    }

    /** Active records keyed by deviceId. Latest wins. */
    private final Map<String, PresenceRecord> records = new ConcurrentHashMap<>();

    public void onDeviceConnected(String deviceId, String person, String room) {
        if (deviceId == null || deviceId.isEmpty()) return;
        records.put(deviceId, new PresenceRecord(deviceId,
                person == null || person.isEmpty() ? "guest" : person,
                room == null ? "" : room,
                CONFIDENCE_BROWSER_HINT,
                System.currentTimeMillis(),
                "browser"));
    }

    /**
     * Voice ack: the user said "I'm in the kitchen" via a recognized command.
     * Replaces (or upgrades) the record for that device with a higher confidence.
     */
    public void setRoomForDevice(String deviceId, String room) {
        if (deviceId == null || deviceId.isEmpty() || room == null || room.isEmpty()) return;
        records.compute(deviceId, (k, prev) -> new PresenceRecord(
                deviceId,
                prev == null ? "guest" : prev.person,
                room,
                CONFIDENCE_VOICE_ACK,
                System.currentTimeMillis(),
                "voice"));
    }

    /**
     * Manual entry (UI button) — same as voice but tagged differently in the
     * source field for the audit view.
     */
    public void setManual(String deviceId, String person, String room) {
        if (deviceId == null || deviceId.isEmpty()) return;
        records.put(deviceId, new PresenceRecord(
                deviceId,
                person == null || person.isEmpty() ? "guest" : person,
                room == null ? "" : room,
                CONFIDENCE_VOICE_ACK,
                System.currentTimeMillis(),
                "manual"));
    }

    public void onDeviceDisconnected(String deviceId) {
        if (deviceId == null) return;
        records.remove(deviceId);
    }

    public Collection<PresenceRecord> snapshot() {
        return new ArrayList<>(records.values());
    }

    /** Who's in {@code room} right now? Empty list if nobody. */
    public List<PresenceRecord> whoIsInRoom(String room) {
        List<PresenceRecord> out = new ArrayList<>();
        if (room == null || room.isEmpty()) return out;
        String want = room.trim().toLowerCase();
        for (PresenceRecord r : records.values()) {
            if (r.room != null && r.room.toLowerCase().equals(want)) out.add(r);
        }
        return out;
    }

    /**
     * Render a compact one-line summary for the LLM system prompt.
     * Example: "Currently home: Aryaman (office, 0.9), guest_a1b (kitchen, 0.5)".
     * Returns the empty string when no records exist.
     */
    public String systemPromptLine() {
        if (records.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("Currently home: ");
        boolean first = true;
        for (PresenceRecord r : records.values()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(r.person);
            if (r.room != null && !r.room.isEmpty()) sb.append(" (").append(r.room).append(")");
        }
        return sb.toString();
    }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        JsonArray arr = new JsonArray();
        for (PresenceRecord r : records.values()) arr.add(r.toJson());
        o.add("records", arr);
        o.addProperty("count", arr.size());
        return o;
    }

    public Map<String, Object> diagnostics() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("activeRecords", records.size());
        return out;
    }

    /** Test seam. */
    public void wipe() { records.clear(); }
}

package com.sentient.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * STRETCH §12: spaced-repetition flashcards (SM-2 grading).
 *
 * <p>Cards live at {@code ~/.sentient_cards.json}, per-master, never
 * replicated (the user's review schedule is intentionally per-device — what
 * you've already learned at home shouldn't be re-reviewed at work).
 *
 * <p>Per-card fields:
 * <ul>
 *   <li>{@code id} — UUID;</li>
 *   <li>{@code deck} — free-form string for grouping;</li>
 *   <li>{@code front}, {@code back} — Q/A;</li>
 *   <li>{@code source} — optional origin tag (e.g. {@code chat:<nodeId>});</li>
 *   <li>{@code ease} — SM-2 ease factor (starts at 2.5, never below 1.3);</li>
 *   <li>{@code interval} — current interval in days;</li>
 *   <li>{@code repetitions} — consecutive successful recalls;</li>
 *   <li>{@code dueDate} — {@code yyyy-MM-dd} when this card is next due;</li>
 *   <li>{@code lastReviewedMs} — best-effort timestamp of last review.</li>
 * </ul>
 *
 * <p>Quality scores follow Wozniak's SM-2:
 * <ul>
 *   <li>0–2: failure — interval resets, repetitions = 0;</li>
 *   <li>3: hard — small interval bump;</li>
 *   <li>4: good — standard interval bump;</li>
 *   <li>5: easy — bigger interval bump.</li>
 * </ul>
 */
public final class FlashcardService {

    private static final Path FILE = Paths.get(
            System.getProperty("user.home"), ".sentient_cards.json");

    private final Path file;
    private final Map<String, Card> cards = new LinkedHashMap<>();
    private final Object lock = new Object();

    public FlashcardService() { this(FILE); }
    public FlashcardService(Path file) {
        this.file = file;
        load();
    }

    public Path file() { return file; }

    public static final class Card {
        public String id;
        public String deck = "default";
        public String front = "";
        public String back = "";
        public String source = "";
        public double ease = 2.5;
        public int interval = 0;          // days
        public int repetitions = 0;
        public String dueDate = "";       // yyyy-MM-dd
        public long lastReviewedMs = 0L;
        public long createdMs = System.currentTimeMillis();

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("deck", deck);
            o.addProperty("front", front);
            o.addProperty("back", back);
            o.addProperty("source", source);
            o.addProperty("ease", ease);
            o.addProperty("interval", interval);
            o.addProperty("repetitions", repetitions);
            o.addProperty("dueDate", dueDate);
            o.addProperty("lastReviewedMs", lastReviewedMs);
            o.addProperty("createdMs", createdMs);
            return o;
        }

        static Card fromJson(JsonObject o) {
            Card c = new Card();
            c.id = o.has("id") ? o.get("id").getAsString() : UUID.randomUUID().toString();
            c.deck = o.has("deck") ? o.get("deck").getAsString() : "default";
            c.front = o.has("front") ? o.get("front").getAsString() : "";
            c.back = o.has("back") ? o.get("back").getAsString() : "";
            c.source = o.has("source") ? o.get("source").getAsString() : "";
            c.ease = o.has("ease") ? o.get("ease").getAsDouble() : 2.5;
            c.interval = o.has("interval") ? o.get("interval").getAsInt() : 0;
            c.repetitions = o.has("repetitions") ? o.get("repetitions").getAsInt() : 0;
            c.dueDate = o.has("dueDate") ? o.get("dueDate").getAsString() : "";
            c.lastReviewedMs = o.has("lastReviewedMs") ? o.get("lastReviewedMs").getAsLong() : 0L;
            c.createdMs = o.has("createdMs") ? o.get("createdMs").getAsLong() : System.currentTimeMillis();
            return c;
        }
    }

    // ── CRUD ───────────────────────────────────────────

    public Card add(String front, String back, String deck, String source) {
        Card c = new Card();
        c.id = UUID.randomUUID().toString();
        c.deck = deck == null || deck.isEmpty() ? "default" : deck;
        c.front = front == null ? "" : front;
        c.back = back == null ? "" : back;
        c.source = source == null ? "" : source;
        // Due immediately so the user can review on day one.
        c.dueDate = LocalDate.now().toString();
        synchronized (lock) {
            cards.put(c.id, c);
            persist();
        }
        return c;
    }

    public boolean remove(String id) {
        synchronized (lock) {
            boolean removed = cards.remove(id) != null;
            if (removed) persist();
            return removed;
        }
    }

    public Card get(String id) {
        return cards.get(id);
    }

    public List<Card> all() {
        synchronized (lock) {
            return new ArrayList<>(cards.values());
        }
    }

    public List<Card> dueToday() {
        return dueBy(LocalDate.now());
    }

    public List<Card> dueBy(LocalDate when) {
        String w = when.toString();
        List<Card> out = new ArrayList<>();
        synchronized (lock) {
            for (Card c : cards.values()) {
                if (c.dueDate == null || c.dueDate.isEmpty()) { out.add(c); continue; }
                if (c.dueDate.compareTo(w) <= 0) out.add(c);
            }
        }
        // Sort by oldest due first.
        out.sort((a, b) -> a.dueDate.compareTo(b.dueDate));
        return out;
    }

    public Set<String> deckNames() {
        Set<String> out = new LinkedHashSet<>();
        synchronized (lock) {
            for (Card c : cards.values()) out.add(c.deck);
        }
        return out;
    }

    /**
     * Apply an SM-2 grade. {@code quality} is 0–5. Returns the updated card.
     * Persists immediately so a power-cut mid-review can't lose progress.
     */
    public Card review(String id, int quality) {
        if (quality < 0) quality = 0;
        if (quality > 5) quality = 5;
        synchronized (lock) {
            Card c = cards.get(id);
            if (c == null) return null;
            apply(c, quality);
            persist();
            return c;
        }
    }

    /** Pure SM-2 application — package-visible so the self-test can drive it directly. */
    static void apply(Card c, int quality) {
        if (quality < 3) {
            c.repetitions = 0;
            c.interval = 1;
        } else {
            if (c.repetitions == 0) c.interval = 1;
            else if (c.repetitions == 1) c.interval = 6;
            else c.interval = (int) Math.round(c.interval * c.ease);
            c.repetitions += 1;
        }
        c.ease = c.ease + (0.1 - (5 - quality) * (0.08 + (5 - quality) * 0.02));
        if (c.ease < 1.3) c.ease = 1.3;
        c.dueDate = LocalDate.now().plusDays(c.interval).toString();
        c.lastReviewedMs = System.currentTimeMillis();
    }

    public Map<String, Object> diagnostics() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalCards", cards.size());
        out.put("dueToday", dueToday().size());
        out.put("decks", deckNames().size());
        out.put("file", file.toString());
        return out;
    }

    // ── Persistence ─────────────────────────────────────

    private synchronized void load() {
        if (!Files.exists(file)) return;
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) return;
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            if (root.has("cards") && root.get("cards").isJsonArray()) {
                JsonArray arr = root.getAsJsonArray("cards");
                synchronized (lock) {
                    cards.clear();
                    for (var el : arr) {
                        Card c = Card.fromJson(el.getAsJsonObject());
                        if (c.id != null && !c.id.isEmpty()) cards.put(c.id, c);
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[FlashcardService] load failed: " + e.getMessage());
        }
    }

    private synchronized void persist() {
        try {
            JsonObject root = new JsonObject();
            JsonArray arr = new JsonArray();
            for (Card c : cards.values()) arr.add(c.toJson());
            root.add("cards", arr);
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(file, root.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[FlashcardService] persist failed: " + e.getMessage());
        }
    }

    /** Test seam. */
    public void wipe() {
        synchronized (lock) {
            cards.clear();
            try { Files.deleteIfExists(file); } catch (IOException ignored) {}
        }
    }
}

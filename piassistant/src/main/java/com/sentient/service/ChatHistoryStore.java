package com.sentient.service;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Session-keyed conversation history shared by all three chat engines
 * (Groq / OpenClaw / Local LLM).
 *
 * Before this store each engine owned one private unsynchronized
 * {@code List<JsonObject>} — a single global conversation regardless of how
 * many tabs/devices were talking, with no isolation between sessions and a
 * data race between concurrent turns. Sharing ONE store across engines also
 * means switching engines mid-conversation keeps the context.
 *
 * History is prompt-window state only (capped, in-memory); the durable
 * record of every turn lives in {@link ChatGraphStore} and
 * {@link MemoryService}. Sessions are evicted LRU beyond {@link #MAX_SESSIONS}.
 */
public final class ChatHistoryStore {

    /** Kept pairs per session (user+assistant = 2 messages per turn). */
    public static final int MAX_TURNS = 10;
    /** LRU cap on tracked sessions — prompt windows only, cheap to rebuild. */
    public static final int MAX_SESSIONS = 50;

    private final Map<String, List<JsonObject>> bySession =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<JsonObject>> eldest) {
                    return size() > MAX_SESSIONS;
                }
            };

    private static String key(String sessionId) {
        return (sessionId == null || sessionId.isBlank()) ? "default" : sessionId;
    }

    /** Copy of the session's messages, oldest first. Never null. */
    public synchronized List<JsonObject> snapshot(String sessionId) {
        List<JsonObject> list = bySession.get(key(sessionId));
        return list == null ? new ArrayList<>() : new ArrayList<>(list);
    }

    /** Append one user/assistant turn and trim to {@link #MAX_TURNS} pairs. */
    public synchronized void appendTurn(String sessionId, String userText, String assistantText) {
        List<JsonObject> list = bySession.computeIfAbsent(key(sessionId), k -> new ArrayList<>());
        list.add(message("user", userText));
        list.add(message("assistant", assistantText));
        while (list.size() > MAX_TURNS * 2) {
            list.remove(0);
            list.remove(0);
        }
    }

    /**
     * Seed a session's prompt window (e.g. rebuilt from the chat graph when the
     * user switches back to an older conversation). No-op if the session
     * already has live history — live turns always win.
     */
    public synchronized void seedIfEmpty(String sessionId, List<JsonObject> messages) {
        String k = key(sessionId);
        List<JsonObject> existing = bySession.get(k);
        if (existing != null && !existing.isEmpty()) return;
        List<JsonObject> list = new ArrayList<>(messages);
        while (list.size() > MAX_TURNS * 2) {
            list.remove(0);
            list.remove(0);
        }
        bySession.put(k, list);
    }

    public synchronized boolean isEmpty(String sessionId) {
        List<JsonObject> list = bySession.get(key(sessionId));
        return list == null || list.isEmpty();
    }

    public synchronized void clear(String sessionId) {
        bySession.remove(key(sessionId));
    }

    public synchronized void clearAll() {
        bySession.clear();
    }

    /**
     * The engines' shared convention: replies starting with these prefixes are
     * user-facing error banners, never real model output, and must not enter
     * history (or agent pipelines).
     */
    public static boolean isErrorReply(String s) {
        return s == null || s.startsWith("Error:") || s.startsWith("Sorry,");
    }

    public static JsonObject message(String role, String content) {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        o.addProperty("content", content);
        return o;
    }
}

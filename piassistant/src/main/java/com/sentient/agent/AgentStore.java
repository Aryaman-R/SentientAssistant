package com.sentient.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Durable storage for agents — one pretty-printed JSON file per agent under
 * {@code ~/.sentient_agents/}. No database: the project persists everything via
 * Gson + flat files (memory NDJSON, op log, flashcards, …) and agents follow
 * suit, so the fat jar stays dependency-light and a user can read / back up an
 * agent by hand.
 *
 * <p>Writes are atomic (temp file + move) and serialised through one lock so a
 * REST read never observes a half-written file mid-step.
 */
public class AgentStore {

    private final Path dir;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final Object lock = new Object();

    public AgentStore() { this(defaultDir()); }

    public AgentStore(Path dir) {
        this.dir = dir;
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            System.err.println("[AgentStore] Could not create " + dir + ": " + e.getMessage());
        }
    }

    public static Path defaultDir() {
        return Paths.get(System.getProperty("user.home"), ".sentient_agents");
    }

    public Path dir() { return dir; }

    /**
     * Allowlist of safe id characters so a REST path param (e.g.
     * {@code DELETE /api/agents/..%2f..%2fvictim}) can never traverse out of
     * {@code ~/.sentient_agents} via {@code dir.resolve(id+".json")}. Minted ids
     * are {@code agt_<hex>_<hex>}; we accept any letters/digits/underscore/hyphen
     * (no dot, slash, or backslash — so no "..", no path separator, no extension trick).
     */
    static boolean isValidId(String id) {
        return id != null && !id.isEmpty() && id.matches("[A-Za-z0-9_-]+");
    }

    public void save(AgentRecord r) {
        if (r == null || !isValidId(r.id)) return;
        synchronized (lock) {
            Path dst = dir.resolve(r.id + ".json");
            Path tmp = dir.resolve(r.id + ".json.tmp");
            try {
                Files.writeString(tmp, gson.toJson(r));
                try {
                    Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicFail) {
                    // Some filesystems (certain network / container mounts) don't
                    // support atomic moves — fall back to a plain replace.
                    Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                System.err.println("[AgentStore] save failed for " + r.id + ": " + e.getMessage());
            }
        }
    }

    public AgentRecord load(String id) {
        if (!isValidId(id)) return null;
        synchronized (lock) {
            Path p = dir.resolve(id + ".json");
            if (!Files.exists(p)) return null;
            try {
                return gson.fromJson(Files.readString(p), AgentRecord.class);
            } catch (Exception e) {
                System.err.println("[AgentStore] load failed for " + id + ": " + e.getMessage());
                return null;
            }
        }
    }

    /** All agents, newest first. Skips any file that won't parse. */
    public List<AgentRecord> list() {
        List<AgentRecord> out = new ArrayList<>();
        synchronized (lock) {
            if (!Files.isDirectory(dir)) return out;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.json")) {
                for (Path p : ds) {
                    try {
                        AgentRecord r = gson.fromJson(Files.readString(p), AgentRecord.class);
                        if (r != null && r.id != null) out.add(r);
                    } catch (Exception ignored) {
                        // skip corrupt / partial file
                    }
                }
            } catch (IOException e) {
                System.err.println("[AgentStore] list failed: " + e.getMessage());
            }
        }
        out.sort((a, b) -> Long.compare(b.createdAt, a.createdAt));
        return out;
    }

    public boolean delete(String id) {
        if (!isValidId(id)) return false;
        synchronized (lock) {
            try {
                return Files.deleteIfExists(dir.resolve(id + ".json"));
            } catch (IOException e) {
                System.err.println("[AgentStore] delete failed for " + id + ": " + e.getMessage());
                return false;
            }
        }
    }
}

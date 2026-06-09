package com.sentient.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * Crash-safe file writes: write the full contents to a sibling {@code .tmp} file,
 * then atomically swap it into place. A power-cut / ENOSPC / kill mid-write leaves
 * the original file intact rather than truncated — important for the durable
 * stores (episodic memory, knowledge graph, flashcards, briefings) that several
 * services rewrite wholesale on every delete/update.
 *
 * <p>Falls back to a plain replace when the filesystem doesn't support atomic
 * moves (some container / network mounts), matching {@code AgentStore.save}.
 */
public final class AtomicWrite {

    private AtomicWrite() {}

    /** Atomically replace {@code path} with {@code content} (UTF-8). */
    public static void writeString(Path path, String content) throws IOException {
        write(path, content.getBytes(StandardCharsets.UTF_8));
    }

    /** Atomically replace {@code path} with {@code lines} joined by '\n' (NDJSON-friendly). */
    public static void writeLines(Path path, List<String> lines) throws IOException {
        writeString(path, lines.isEmpty() ? "" : String.join("\n", lines) + "\n");
    }

    /** Atomically replace {@code path} with {@code bytes}. Creates parent dirs as needed. */
    public static void write(Path path, byte[] bytes) throws IOException {
        Path parent = path.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.write(tmp, bytes);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}

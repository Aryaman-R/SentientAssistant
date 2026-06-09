package com.sentient.mesh;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Phase 5 hardening: prove that the per-master replication blacklist is
 * actually enforced. The mesh promise is that vault, auth state, OAuth
 * tokens, and {@code .env}-style API keys NEVER cross the mesh — replicating
 * those would turn one compromised master into a key-leak across every peer.
 *
 * <p>This test:
 * <ol>
 *   <li>Lays down a sandboxed home dir with realistic-looking
 *       {@code ~/.sentient_vault.json}, {@code ~/.sentient_auth.json},
 *       {@code piassistant/spotify_token.json} fixtures.</li>
 *   <li>Boots a {@link ReplicatedDoc} + applies a mix of mutations that
 *       <em>should</em> replicate (profile.username, habits, taskLists) and
 *       a couple that <em>should NOT</em> (vault.openai_key, auth.token).</li>
 *   <li>Asserts that the per-master files exist with their original bytes
 *       intact — the op log apparatus never touched them.</li>
 *   <li>Scans every line of the op log and asserts that no op has a
 *       {@code target} that begins with one of the forbidden prefixes
 *       ({@code vault.}, {@code auth.}, {@code oauth.}, {@code env.},
 *       {@code apiKey.}, {@code spotify.token}, {@code googleAuth.}).</li>
 * </ol>
 *
 * <p>If a future refactor accidentally routes a vault field through
 * {@link ReplicatedDoc#setLwwString} or similar, this scenario fails loudly.
 */
public final class MeshExclusionScenario {

    /** Path prefixes that are forbidden from ever appearing in the op log. */
    static final String[] FORBIDDEN_PREFIXES = {
            "vault.", "auth.", "oauth.", "env.",
            "apiKey.", "spotifyToken.", "googleAuth.",
            "vaultKey.", "credentials."
    };

    public static void main(String[] args) throws Exception {
        try {
            testExcludedPathsNeverEnterOpLog();
            testPerMasterFilesUntouched();
            testStaleOpsAreLwwIgnoredButPersisted();
            System.out.println("[MeshExclusionScenario] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[MeshExclusionScenario] FAILED: " + ae.getMessage());
            ae.printStackTrace(System.err);
            System.exit(1);
        } catch (Exception e) {
            System.err.println("[MeshExclusionScenario] ERROR: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(2);
        }
    }

    // ── Test 3: stale (out-of-order) ops lose under LWW but are NOT dropped ──
    //
    // A previous "anti-replay" window discarded any op whose HLC.wall was more
    // than 5 min behind the per-origin high-water mark. That silently broke
    // strong-eventual-consistency: a legitimately old op relayed via a third
    // master would be dropped forever and never re-derived. Correct behaviour:
    // ingest + persist every non-duplicate op and let LWW pick the winner.
    // Replay protection is the lossless op-id dedup, nothing else.

    private static void testStaleOpsAreLwwIgnoredButPersisted() throws Exception {
        Path home = Files.createTempDirectory("mesh-replay-");
        Path oplogPath = home.resolve(".sentient_mesh_oplog.ndjson");
        String myId = MasterId.load(home.resolve(".sentient_master_id"));

        OpLog log = new OpLog(oplogPath);
        ReplicatedDoc doc = new ReplicatedDoc(myId, log);
        doc.load();

        long now = System.currentTimeMillis();
        long longAgo = now - (60L * 60 * 1000); // 1 hour ago

        // Fresh op — accepted + materialized.
        HLC freshHlc = new HLC(now, 0, "peer-1");
        Op fresh = Op.lwwSet(freshHlc, "profile.username",
                new com.google.gson.JsonPrimitive("peer-1-user"), "peer-1");
        require(doc.applyRemote(fresh), "fresh op accepted");
        require("peer-1-user".equals(doc.state().lwwString("profile.username", "")),
                "fresh op materialized");

        // Stale op from the SAME origin: LWW must ignore it (older HLC) without
        // clobbering state — but it must STILL be persisted so the mesh converges.
        HLC ancientHlc = new HLC(longAgo, 0, "peer-1");
        Op ancient = Op.lwwSet(ancientHlc, "profile.username",
                new com.google.gson.JsonPrimitive("stale-value"), "peer-1");
        boolean changed = doc.applyRemote(ancient);
        require(!changed, "stale op is LWW-ignored (no register change)");
        require("peer-1-user".equals(doc.state().lwwString("profile.username", "")),
                "stale op did NOT clobber the newer value");
        require(log.contains(ancient.id),
                "stale op STILL persisted to the op log (convergence preserved, not dropped)");

        // The ONLY thing dedup drops is an exact replay of the same op id.
        require(!doc.applyRemote(ancient), "exact replay (same op id) is a no-op");

        cleanup(home);
        System.out.println("[MeshExclusionScenario] stale ops LWW-ignored but persisted (no lossy drop)");
    }

    // ── Test 1: forbidden paths never appear in the op log ──

    private static void testExcludedPathsNeverEnterOpLog() throws Exception {
        Path home = Files.createTempDirectory("mesh-exclusion-");
        Path oplogPath = home.resolve(".sentient_mesh_oplog.ndjson");
        String masterId = MasterId.load(home.resolve(".sentient_master_id"));

        OpLog log = new OpLog(oplogPath);
        ReplicatedDoc doc = new ReplicatedDoc(masterId, log);
        doc.load();

        // Allowed mutations.
        doc.setLwwString("profile.username", "Aryaman");
        doc.addToSet("profile.habits", "running");
        doc.addToSet("profile.habits", "reading");
        doc.setLwwString("taskLists.work.items.t1.title", "ship phase 5");
        doc.setLwwInt("profile.restrictionMode", 0);

        // Repeated mutations, lots of churn, to make sure nothing accidentally
        // routes secrets onto the wire when the log gets bigger.
        for (int i = 0; i < 20; i++) {
            doc.addToSet("profile.goals", "goal-" + i);
        }

        // Defence in depth: the local mutators must now REFUSE excluded paths
        // outright (return null), not merely rely on callers being careful.
        require(doc.setLwwString("vault.openai_key", "sk-should-be-refused") == null,
                "vault.* write must be refused by the mutator");
        require(doc.setLwwInt("auth.failedAttempts", 3) == null,
                "auth.* write must be refused by the mutator");
        require(doc.addToSet("credentials.services", "github") == null,
                "credentials.* write must be refused by the mutator");

        // Now scan the entire op log and verify NO line carries a path with a
        // forbidden prefix. (Ops serialize the location under the "path" key —
        // the previous scan looked for "target", which ops never emit, so the
        // tripwire silently always passed.)
        List<String> forbiddenLines = new ArrayList<>();
        for (String line : Files.readAllLines(oplogPath, StandardCharsets.UTF_8)) {
            for (String prefix : FORBIDDEN_PREFIXES) {
                if (line.contains("\"path\":\"" + prefix)) {
                    forbiddenLines.add(line);
                }
            }
        }
        require(forbiddenLines.isEmpty(),
                "op log must not contain forbidden prefixes; got " + forbiddenLines.size()
                        + " offending line(s): " + forbiddenLines);

        // Also assert that the diagnostics state has at least the allowed paths.
        long lwwPaths = ((Number) doc.state().diagnostics().getOrDefault("lww_paths", 0)).longValue();
        long orsetPaths = ((Number) doc.state().diagnostics().getOrDefault("orset_paths", 0)).longValue();
        require(lwwPaths >= 3, "expected ≥3 LWW paths, got " + lwwPaths);
        require(orsetPaths >= 2, "expected ≥2 OR-Set paths, got " + orsetPaths);

        cleanup(home);
        System.out.println("[MeshExclusionScenario] op log scan clean (no forbidden targets)");
    }

    // ── Test 2: per-master files exist + were not touched by the mesh layer ──

    private static void testPerMasterFilesUntouched() throws Exception {
        Path home = Files.createTempDirectory("mesh-exclusion-files-");

        // Lay down realistic fixtures.
        Path vault = home.resolve(".sentient_vault.json");
        Path vaultKey = home.resolve(".sentient_vault_key");
        Path auth = home.resolve(".sentient_auth.json");
        String vaultBody = "{\"openai_key\":\"sk-DO-NOT-LEAK-this-is-fake\",\"version\":1}";
        String vaultKeyBody = "AAAA-FAKE-KEY-BYTES-AAAA";
        String authBody = "{\"sharedPasswordHash\":\"deadbeef\",\"devices\":[]}";
        Files.writeString(vault, vaultBody);
        Files.writeString(vaultKey, vaultKeyBody);
        Files.writeString(auth, authBody);

        // Boot a doc + mutate replicated state.
        Path oplogPath = home.resolve(".sentient_mesh_oplog.ndjson");
        String masterId = MasterId.load(home.resolve(".sentient_master_id"));
        OpLog log = new OpLog(oplogPath);
        ReplicatedDoc doc = new ReplicatedDoc(masterId, log);
        doc.load();
        doc.setLwwString("profile.username", "Sentinel");
        doc.addToSet("profile.habits", "guarding-secrets");

        // Per-master files must still hold their original bytes — the mesh
        // layer must never have read or rewritten them.
        require(Files.readString(vault).equals(vaultBody),
                "vault file unchanged");
        require(Files.readString(vaultKey).equals(vaultKeyBody),
                "vault key file unchanged");
        require(Files.readString(auth).equals(authBody),
                "auth file unchanged");

        cleanup(home);
        System.out.println("[MeshExclusionScenario] per-master fixtures untouched");
    }

    private static void cleanup(Path home) {
        try {
            try (var s = Files.walk(home)) {
                s.sorted(java.util.Comparator.reverseOrder())
                  .forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) {} });
            }
        } catch (IOException ignored) {}
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}

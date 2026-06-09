# Changelog

## Hardening & cleanup pass (branch `chore/hardening-and-cleanup`)

A full audit of every subsystem followed by a security/correctness/cleanup
sweep. The build is green and **all 15 self-tests/scenarios pass** (now run
automatically by `mvn package` — see *Testing* below). Each bullet links to the
commit area; see `git log` on this branch for the full diffs.

### Highlights (security + correctness)

- **Vault password no longer leaks to disk.** The credential auto-fill carried a
  cleartext password through `broadcast()` into the durable event log
  (`~/.sentient_events.ndjson`), violating the vault's "AI sees names only"
  design. The autofill is now delivered only to the requesting device (not
  broadcast to every tab), `autofill_request` is excluded from the event log,
  and the log redacts any secret-named field as defence in depth.
- **DOM-XSS in chat fixed.** LLM/user/mesh/briefing/presence strings went through
  `marked.parse()` straight into `innerHTML`. New `safeMarked()` HTML-escapes
  first, runs markdown only, and strips `javascript:`/`data:` URLs; all the
  Settings renders now escape interpolated values too.
- **Mesh CRDT convergence restored.** The Phase-5 "anti-replay" window
  permanently dropped legitimately-old ops relayed via a third master (breaking
  strong-eventual-consistency in a 3+ master mesh). Replaced with the lossless
  op-id dedup; LWW/OR-Set idempotency handles staleness.
- **Mesh secret-exclusion now enforced + tested for real.** Previously "by
  construction" only, and its tripwire test scanned the wrong JSON key so it
  always passed. `ReplicatedDoc` now refuses `vault./auth./oauth./…` paths in
  both local mutators and `applyRemote`, and the test has teeth.
- **Mesh WebSocket "Send pending" race fixed.** `MeshSyncClient` issued
  `WebSocket.sendText` from two threads without awaiting the prior future
  (intermittent sync failures); sends are now chained. This also de-flaked
  `MeshSyncScenario` (was ~1-in-6, now 10/10).
- **Agent path traversal closed.** `AgentStore` validated the id against a safe
  allowlist before `dir.resolve(id+".json")` (was unauthenticated on a
  no-password install). Plus a fix for a `resume()` double-dispatch race.
- **Password hashing upgraded to PBKDF2** (120k iterations) with transparent
  one-time migration from the legacy single-round SHA-256; changing an existing
  password now requires the current one.

### UX / robustness

- Chat replies kept their **markdown** (lists, code blocks, paragraphs) —
  `cleanResponse` was collapsing all whitespace into one run-on line.
- **Per-turn response control** — two concurrent chats (tabs, or voice + web) no
  longer clobber each other's streaming/stop; a second tab no longer wipes the
  first tab's conversation history.
- **Remote clients work** — ~38 bare `fetch('/api/...')` calls bypassed the
  master-host override; the `fetch` wrapper now routes them to the pinned master.
- **Windows browser auto-open**, calendar `?days=` input guard, empty
  (command-only) reply no longer streams a blank bubble, OAuth refresh races
  (Spotify/Google) serialized, TTS temp WAVs cleaned up, atomic (crash-safe)
  writes for the memory/KG/flashcard/briefing stores.

### Cleanup

- Removed the **dead vision stack** (DashboardView, CameraService, GeminiService,
  OpenAIService) + JavaFX + OpenCV deps → shaded jar **307 MB → 183 MB (−40%)**.
- Removed committed junk (7 JVM crash dumps, `dependency-reduced-pom.xml`,
  `models.json`, `nbactions.xml`, a stray `.code-workspace` in a source package)
  and `.gitignore`d the patterns.
- Unified the triplicated, drifted chat system prompt into one `Prompts` class;
  wired the previously-silent `SET_USERNAME` / `SET_RESTRICTION` / `ADD_*`
  command handlers.

### Testing

- `mvn package` now **runs every self-test** (via `SelfTestRunner` +
  exec-maven-plugin) and fails the build on any failure. Use `-DskipTests` to
  skip. Run them by hand: `java -cp "target/classes:$(cat /tmp/cp.txt)" com.sentient.SelfTestRunner`.
- New tests: **MemorySelfTest** (the BM25 store had zero coverage),
  **ListenerSelfTest** (wake-word matcher), and agent **delete-while-running** +
  **shutdown-parks** paths.

---

## Deferred / next steps

Lower-severity or larger-scope items intentionally left for a follow-up
(documented rather than half-shipped):

- **Full per-session chat history.** Today history is shared (single-user
  design); only the multi-tab clobber was fixed. True per-speaker/per-device
  isolation (STRETCH §3) is a larger refactor across all three engines.
- **Shared `GoogleTokenStore`.** GoogleTasks + GoogleCalendar share one token
  file; refreshes are now synchronized, but a single shared store would fully
  remove the cross-service refresh-token clobber risk.
- **Vendor `marked` + a sanitizer locally.** It's pinned (`@12.0.0`) and output
  is sanitized, but it's still CDN-loaded (breaks pure-offline installs) with no
  SRI. Vendoring `marked.min.js` + bundling DOMPurify would close both.
- **Wire the EventLog read side.** `readSince`/`typeHistogram` exist but aren't
  consumed; the BriefingService still renders from the profile only. Hooking
  them up (plus nightly KG auto-extraction) is the §7 anomaly-corpus feature.
- **Command-tag registry.** `Prompts` is now the single prompt source, but a
  typed registry that generates both the prompt list *and* the server dispatch
  would prevent any future advertised-vs-handled drift.
- **Smaller hardening:** per-target consent gate for `remote_action` OS control;
  per-instance TTS playback state; atomic egress stat counters; string-aware
  JSON5 trailing-comma stripper; backpressure on the agent work queue. All
  low-severity; see the audit notes / inline TODOs.

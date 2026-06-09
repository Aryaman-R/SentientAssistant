# Sentient Assistant — Architecture

A personal-assistant web application served by an embedded Java/Javalin web server. Originally a JavaFX desktop app, now a browser-served UI on port 7070. Designed for a "master device" install — one machine runs the server, every other device (phone, laptop, tablet) opens it in a browser.

This document is the reference for what exists today (the `Web-Server` branch). Continuity issues found during audit are listed at the bottom.

## High-level topology

```
┌─────────────────────────────┐                ┌────────────────────────┐
│  Master device (Pi / Mac)   │                │  Client device         │
│                             │                │  (any browser)         │
│  ┌─────────────────────┐    │   ws://:7070   │                        │
│  │  Java app (Javalin) │◄───┼────────────────┤  index.html + app.js   │
│  │  + Listener (mic)   │    │   http://:7070 │  + Spotify Web SDK     │
│  │  + Piper TTS        │    │                │                        │
│  │  + Groq HTTP client │    │                └────────────────────────┘
│  └──────────┬──────────┘    │
│             │               │   ┌─── Groq API (cloud)
│             ├───────────────┼───┤
│             │               │   ├─── Spotify API
│             │               │   ├─── Google Tasks / Calendar
│             │               │   └─── User-defined webhooks
│  user_profile.json (state)  │
└─────────────────────────────┘
```

Once the OpenClaw integration lands (phase 3 of the current branch), the Groq HTTP client is replaced/augmented by a call to a locally-installed OpenClaw gateway at `http://127.0.0.1:18789/v1/chat/completions`. OpenClaw, in turn, fans out to Anthropic/OpenAI/Google/etc. and exposes Composio tools via MCP.

## Module map

### `com.sentient` (entry)

| File | Role |
|---|---|
| `Launcher.java` | Trivial wrapper — calls `App.main()`. The maven-shade plugin points at it as the fat-jar main class. |
| `App.java` | Boots `WebServer`, installs a shutdown hook. |
| `WebServer.java` | The whole HTTP + WebSocket surface. ~1100 lines. Mounts static files from `/web` (classpath), handles all REST routes, dispatches WS messages, owns the `Listener` (mic) and orchestrates the TTS streaming. |

### `com.sentient.service`

| File | Role |
|---|---|
| `GroqService.java` | The brain. Three model "routes" — ROUTER (`llama-3.1-8b-instant`) decides CHAT vs THINK; CHAT (`llama-3.3-70b-versatile`) handles conversation + command emission; THINK (`qwen/qwen3-32b`) handles reasoning. Vision via `meta-llama/llama-4-scout-17b-16e-instruct`. Maintains a 20-message rolling history for the CHAT path only. PDF/text attachments are extracted into the prompt; images are sent as base64 to the vision model. |
| `Prompts.java` | Single source of truth for the chat persona + `[CMD:...]` command catalogue. Groq (CHAT route), OpenClaw, and Local all delegate here, so the advertised command set can't drift between engines. |
| `SpotifyService.java` | Wraps the Spotify Web API SDK. Handles OAuth, playback control, AI DJ (calls back into Groq to generate search queries), playlist CRUD. |
| `GoogleTasksService.java` | Google Tasks OAuth + push/pull bridge between local task lists and Google. |
| `GoogleCalendarService.java` | Same shape as GoogleTasksService for Calendar. Shares the OAuth file with Tasks. |
| `AutomationService.java` | Generic webhook dispatcher. User registers `name → URL` (http(s) only); AI can emit `[CMD:AUTOMATE:name]` to trigger. |
| `Listener.java` | Vosk-based always-on speech recognition. Emits partial/final transcripts on a callback. Gated by a `ttsSpeaking` flag so the system doesn't hear its own voice. |
| `TextToSpeech.java` | Piper voice synthesis (chorus + ONNX runtime). Returns a WAV file that the WebServer broadcasts as base64 over WS while also playing locally. |

### `com.sentient.util`

| File | Role |
|---|---|
| `ProfileManager.java` | Singleton owning `user_profile.json`. Includes a migration path from the old flat `tasks: [...]` shape to the new `taskLists: [...]` shape. Auto-saves on every mutation. |
| `EnvLoader.java` | Reads `.env` (walks up 3 directories from CWD) into a map, falls back to `System.getenv` for unknown keys. |

> The old `com.sentient.view` JavaFX package (`DashboardView`) and the
> `CameraService` / `GeminiService` / `OpenAIService` legacy stubs were deleted in
> the hardening pass — they were dead code and dragged in the JavaFX + OpenCV
> deps. See `CHANGELOG.md`.

### `src/main/resources/web` (frontend)

| File | Role |
|---|---|
| `index.html` | Static layout with 7 panels (HOME/STUDY/TASKS/CALENDAR/SLEEP/SPOTIFY/SETTINGS). Each panel's nav button toggles `display:none`. |
| `app.js` | ~2400 LOC, no framework. Manages: WS connection (with auto-reconnect + keep-alive pings), the per-panel logic, settings persisted in `localStorage`, the focus timer, the Spotify Web Playback SDK, the calendar grid renderer, and chat rendering with markdown via `marked`. |
| `styles.css` | ~2300 LOC. Theme variables, the panel-flex grid, the sidebar. |

## Runtime data flow — a single chat turn

```
browser                       WebServer.java                    GroqService           TTS / WS
   │                                │                                │                   │
   │  WS {type:"chat",text:...}     │                                │                   │
   ├───────────────────────────────►│                                │                   │
   │                                │  processCommand(prompt,...)    │                   │
   │                                ├───────────────────────────────►│                   │
   │                                │                                │  Groq API (HTTPS) │
   │                                │                                ├──────────────────►│
   │                                │                                │◄─────── response  │
   │                                │◄───────── completion           │                   │
   │                                │  extractCommands(...)          │                   │
   │                                │  ── server-side commands:      │                   │
   │                                │     CREATE_PLAYLIST,           │                   │
   │                                │     ADD_EVENT, ADD_TASK,       │                   │
   │                                │     REMOVE_TASK, AUTOMATE,     │                   │
   │                                │     ADD/REMOVE_COMMITMENT      │                   │
   │                                │  ── client-side commands       │                   │
   │                                │     broadcast as type:"command"│                   │
   │  WS {type:"command",action:...}│                                │                   │
   │◄───────────────────────────────┤                                │                   │
   │                                │       TextToSpeech.generate()  │                   │
   │                                ├──────────────────────────────────────────────────►│
   │                                │       split words, broadcast chat_word per delay  │
   │  WS {type:"chat_word",word:..} │                                                   │
   │◄───────────────────────────────┤                                                    │
   │  WS {type:"tts_audio",         │                                                    │
   │       audioData: base64WAV}    │                                                    │
   │◄───────────────────────────────┤                                                    │
   │  WS {type:"chat_done"}         │                                                    │
   │◄───────────────────────────────┤                                                    │
```

If the AI included `[CMD:CONTINUE_CONVERSATION]`, after the audio finishes the server either:
- Restarts the local `Listener` (when `playOnServer=true`), or
- Broadcasts `{type:"web_record"}` so the browser starts its own `webkitSpeechRecognition`.

## WebSocket message contract

### Client → Server

| `type` | Payload | Meaning |
|---|---|---|
| `init` | `sessionId` | New browser tab connecting. Triggers session-profile extraction + history clear when the ID changes. |
| `chat` | `text`, `source?` (`"web"` skips server-side audio playback), `modelOverride?` (`AUTO`/`CHAT`/`THINK`), `image?` (base64 data URL), `fileName?`, `fileType?` | A user message. |
| `record` | — | Start the server-side mic listener. |
| `stop` | — | Cancel an in-flight response (stops streaming text + audio). |
| `ping` | — | Keep-alive. |

### Server → Client (all WS clients via broadcast)

| `type` | Payload | Meaning |
|---|---|---|
| `system` | `text` | A system message (e.g. welcome banner). |
| `voice_partial` | `text` | Live mic transcript while listening. |
| `voice_final` | `text` | Final transcript — auto-sent as chat. |
| `voice_state` | `listening: bool` | Mic state changed. |
| `chat_word` | `word` | One word of streamed AI output. |
| `chat_done` | — | End of message. |
| `tts_audio` | `audioData` (base64 WAV) | Audio for the just-streamed message. |
| `command` | `action`, `param?`, plus action-specific extras | Client-side command (panel switch, timer, etc.). |
| `web_record` | — | Tells the browser to start its own SpeechRecognition. |

## REST endpoints (selected)

All mounted in `WebServer.setupRestEndpoints`.

- Profile: `GET/PUT /api/profile`
- Tasks: `/api/tasklists`, `/api/tasklists/{name}`, `/api/tasklists/{name}/tasks`, plus legacy flat `/api/tasks`
- Commitments: `/api/commitments`, `/api/commitments/{name}`
- Spotify: `auth`, `callback`, `status`, `token`, `playlists`, `featured`, `playlist/{id}/tracks`, `search`, `play`, `pause`, `resume`, `skip`, `previous`, `playback`, `ai-dj`, `devices`, `transfer`, `playlist/create`, `playlist/{id}/tracks` (POST)
- Automation: `GET /api/automation`, `POST /api/automation/register`, `POST /api/automation/trigger`
- Google Tasks: `status`, `auth`, `callback`, `push`, `pull`
- Google Calendar: `refresh-auth`, `status`, `events` (GET/POST), `events/{id}` (DELETE/PUT)

## Persistent state

| File | Owner | Purpose |
|---|---|---|
| `piassistant/user_profile.json` | `ProfileManager` | All user state: profile fields, taskLists, commitments, alarms, events. Auto-saved. |
| `piassistant/.env` | `EnvLoader` | API keys (`GROQ_API_KEY`, `SPOTIFY_CLIENT_ID/SECRET`, `GOOGLE_CLIENT_ID/SECRET`, etc.). |
| `piassistant/google_auth.json` (created at runtime) | Google services | OAuth tokens for Tasks + Calendar. |
| `piassistant/spotify_token.json` (created at runtime) | Spotify service | OAuth tokens. |

## Build & run

- Source: Java 17, Maven
- Main entry: `com.sentient.Launcher`
- Build a fat jar: `mvn package` → `piassistant/target/sentient-assistant-1.0-SNAPSHOT.jar`
- Run: `java -jar piassistant/target/sentient-assistant-1.0-SNAPSHOT.jar` (or `mvn javafx:run` — the `javafx-maven-plugin` is configured but the JavaFX deps are largely dead weight; see issues below)
- Then open `http://localhost:7070`

## Known issues & status

Most of the issues this doc previously tracked (and the pre-OpenClaw "what's
next" plan) have shipped. The recent `chore/hardening-and-cleanup` pass resolved
the rest — see `CHANGELOG.md` for the full list. Resolved highlights:

- Vision/credential **security**: vault-password disk leak, chat DOM-XSS,
  PBKDF2 password hashing, agent path traversal, mesh secret-exclusion.
- **Cleanup**: dead JavaFX/OpenCV stack removed (jar 307 MB → 183 MB); committed
  crash dumps / `models.json` / `nbactions.xml` / stray workspace removed.
  (`.env`, the fat jar, `user_profile.json`, and `.DS_Store` are already
  untracked + `.gitignore`d.)
- **Correctness**: mesh CRDT convergence + WS send race, agent double-dispatch,
  markdown flattening, per-turn response control, atomic memory writes.
- **Engines**: the triplicated chat prompt is unified in `Prompts.java`; the
  previously-silent `SET_USERNAME`/`SET_RESTRICTION`/`ADD_*` commands now work.
- **Tests**: `mvn package` runs all 15 self-tests (incl. the new
  `MemorySelfTest` / `ListenerSelfTest`) and fails on any regression.

Still open (deferred — see `CHANGELOG.md` "Next steps"): full per-session chat
history, a shared `GoogleTokenStore`, vendoring `marked` locally, wiring the
EventLog read side, and `GroqService`'s monolithic provider coupling
(`ChatService` interface refactor).

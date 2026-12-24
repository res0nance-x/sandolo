# Sandolo: A Local Desktop Notebook for Venice.AI

*Building a tiny Kotlin + WebView2 console because juggling 400+ AI models in a web UI and a pile of CLI flags got old fast.*

*(Named after the sandolo — a smaller, lighter flat-bottomed cousin of the Venetian gondola.)*

If you spend enough time messing around with Venice.AI's API, you eventually end up with a chaotic mix of browser tabs, half-remembered curl commands, a folder full of randomly named `output.mp4` files, and no idea which video model takes which parameters.

I wanted one desktop window where I could treat the whole API like a Mathematica-style scratchpad: type a prompt, get a numbered cell back, poke at images/video/audio/chat in the same timeline, and chain one result straight into the next without re-uploading files. I also didn't want to drag Electron or a giant React build step into a weekend project.

So I built **Sandolo**. It's a small Kotlin/JVM app talking to a plain TypeScript frontend inside a native Windows WebView2 window — no bundler, no Node runtime at launch, and your API key never leaves the backend.

---

## What It Actually Does

Everything lives in a scrollable list of cells (`@1`, `@2`, `@3`, ...) with a single dock at the bottom. You can click through six mode tabs — **Chat**, **Image**, **Edit**, **Video**, **Audio**, and **Tools** — or ignore the mouse entirely and drive it with slash commands:

- **Chat & Responses:** Streaming chat with Markdown rendering, optional thinking/reasoning output, web/X search citations, character slugs, and multi-turn threads (continue from any earlier cell).
- **Images & Editing:** Generate, single-image edit, multi-image edit (1–3 inputs), background removal, and 2×/4× upscaling, plus optional style reference images.
- **Video (all the sub-modes):** Text-to-video, image-to-video, reference-to-video, video-to-video, extend, and upscale — all wired to the same async queue poller with progress updates.
- **Audio:** Text-to-speech (plus voice cloning with your own reference clip), music/SFX generation, and audio/video transcription with optional timestamps.
- **Tools & API plumbing:** Standalone web search, URL scraping to Markdown, document parsing (PDF/DOCX/PPTX/XLSX/TXT), embeddings, balance and usage checks, character browser, model search, traits/compatibility dumps, and crypto RPC network listings.

### `@N` Cell Chaining & Shortcuts

The bit I use the most is **`@N` chaining**. If cell `@4` generates an image, you can switch to Edit or I2V (or type `/bg @4` or `/i2v @4 slow camera push-in`) and the server grabs the local file from cell 4 automatically. Drag-and-drop works too, and any cell can be popped out into its own native window.

Useful shortcuts:
- `Enter` — Run prompt · `Shift+Enter` — Newline
- `/` — Slash command autocomplete
- `@` — Reference a previous cell's output
- `Ctrl+R` — Search command history
- `Ctrl+M` — Open model picker (with recents, favorites, and a *Private only* toggle)

### Slash Commands

| Command | Action |
|---|---|
| `/img`, `/image` | Generate image |
| `/edit`, `/multiedit` | Single or multi-image (1–3) edit |
| `/upscale`, `/bg` | Upscale image (2×/4×) or remove background |
| `/vid` (`/t2v`), `/i2v`, `/r2v`, `/v2v`, `/extend`, `/vupscale` | Video generation / edit / extend / upscale |
| `/tts`, `/music` (`/sfx`), `/stt` | Speech, music/SFX, or audio/video transcription |
| `/search`, `/scrape`, `/parse` | Web search, URL to Markdown, or doc parsing |
| `/embed`, `/responses` | Embeddings or Responses API |
| `/characters`, `/balance`, `/usage` | Character browser, balance/limits, usage history |
| `/models`, `/traits`, `/compat`, `/crypto` | Catalog search, traits/compat maps, crypto RPC networks |
| `/help`, `/clear` | Inline command reference or clear notebook |

---

## How It's Bolted Together

I kept the stack pretty boring on purpose so it stays easy to tweak:

- **Local HTTP + WebSocket server (Kotlin/JVM):** Runs on `localhost` with an ephemeral port using my own `R3` library's `WebServer` (`r3.http`, `r3.content`, `r3.key`, `r3.org.json`). On startup it mints a random 128-bit startup key (`http://localhost:<port>/<startupKey>`), trades it for a cookie (`sandolo_token`), and enforces a `Host`/`Origin` check.
- **Native WebView2 via JNA:** Instead of bundling Chromium, it loads `lib/webview.dll` + `lib/WebView2Loader.dll` straight from JNA (`com.sun.jna:jna:5.19.1` + `jna-platform:5.19.1`). It subclasses the Win32 `WndProc` to save and restore exact window bounds and maximized state in `window.json` (clamped to the nearest monitor work area so a disconnected display never strands the window off-screen). On non-Windows machines — or with `--browser` — it just opens your default browser instead.
- **Plain TypeScript UI:** Zero frameworks and zero bundlers — Gradle runs `npx tsc` to compile ES2022 modules in `src/main/resources/web/js/`. The Markdown renderer builds DOM nodes directly via `document.createElement` (zero `innerHTML`).
- **Live model catalog with offline fallback:** On boot it refreshes Venice's model list, traits, compat map, and image styles in the background and caches them in `~/.sandolo/models-cache.json`. If offline, it falls back to a local `D:\data\venice\models.txt` snapshot if present (465 models in my snapshot test: 146 text, 55 image, 40 inpaint, 198 video across 6 sub-modes, 11 TTS, 5 ASR, 9 embedding, and 1 upscale — 128 marked private).

### Project Layout

```text
src/main/kotlin/sandolo/
├── Main.kt                       # CLI flags, R3 server bootstrap, WebView2 / browser launch, network guard
├── api/VeniceClient.kt           # HTTP/SSE/multipart client, magic-byte & MIME helpers, error parsing
├── config/
│   ├── SandoloConfig.kt          # API key precedence, outputs dir, atomic JSON writes
│   └── PreferenceStore.kt        # Active mode, favorite/recent models, defaults, TTS voices, spend cap
├── gui/
│   ├── NativeResources.kt        # Resolves lib/, web/, and .webview/ relative to JAR or working dir
│   ├── WebView.kt                # JNA wrapper + Win32 icon & WndProc placement hook
│   ├── WebViewLib.kt             # C API bindings for webview.dll
│   └── WindowPlacementStore.kt   # Monitor-clamped window.json persistence
├── models/ModelCatalog.kt        # Live API + cache + models.txt fallback catalog & sub-mode classifier
├── server/SandoloApiHandler.kt   # /api/* routes, WebSocket events, slash commands, async video/music pollers
└── session/SandoloSession.kt     # Cell persistence, media registry, chat history chain, active jobs

src/main/resources/web/
├── index.html, popout.html       # Main notebook UI & native pop-out cell view
├── css/sandolo.css               # Dark theme styles
├── favicon.svg, favicon.ico      # Sandolo icon
├── tsconfig.json                 # ES2022 module TypeScript config
└── js/*.ts                       # api, main, markdown, model-picker, params-panel, popout, renderers, types

lib/
├── webview.dll                   # Native webview wrapper (Windows)
└── WebView2Loader.dll            # Microsoft WebView2 loader (Windows)
```

---

## Keeping It Paranoid About Keys and Money

Even for a personal local tool, there are a few things I didn't want to regret later:

- **Keys stay server-side:** API key resolution order is:
  1. `VENICE_API_KEY` environment variable
  2. `~/.sandolo/config.json` (`api_key`)
  3. `~/.venice/config.json` (`api_key`)

  The UI only ever receives a status object (`configured`, `source`, and boolean flags) — never the secret itself.
- **Local-only WebView guard:** Before navigating, `Main.kt` injects an init script wrapping `fetch`, `XMLHttpRequest`, and `WebSocket` so frontend JS physically cannot talk to anything outside `localhost` / `127.0.0.1` / `[::1]`. `VeniceClient` also sets `HttpClient.Redirect.NEVER` so it won't follow redirects with an `Authorization` header attached.
- **Spend cap & resumable async jobs:** Before queueing a video or music job, Sandolo hits the quote endpoint and refuses to submit if the estimate exceeds your configured `maxUsdCap`. Once queued, it persists `pendingJob` (`queueId` and any one-time `download_url`) straight to `session.json` before polling starts — so if you cancel locally or crash mid-render, you can hit **Resume** instead of paying for the render twice. After downloading locally, it can optionally tell Venice to delete the remote copy (`autoCleanupRemote`, enabled by default).

---

## Little API Quirks Along the Way

- `/image/multi-edit` expects `modelId` instead of `model`. That one cost a few minutes of staring at a 400 error.
- Balance checks try the billing endpoint first, then quietly fall back to `/api_keys/rate_limits` if you're using an Inference key instead of an Admin key.
- Responses carrying `x-venice-deprecated: true` surface a warning banner with a one-click button to switch to `x-venice-deprecated-replacement`.
- Returned images get their file extension sniffed from magic bytes (PNG/JPEG/WebP), and MP4 headers are checked explicitly instead of blindly trusting response headers.
- Chat streams are batched in ~35 ms deltas over WebSocket so fast tokens don't thrash DOM layout.
- Right now, `e2ee-*` models are explicitly run in TEE proxy mode (`enable_e2ee: false`) with a notice in the cell since client-side E2EE attestation isn't wired up yet.

---

## Building from Source

### Prerequisites

- **JDK 25** (Gradle uses `jvmToolchain(25)` with the Foojay resolver convention plugin)
- **Node.js / npm** (for `npx tsc` — invoked by the Gradle `compileTypescript` task inside `src/main/resources/web`)
- **Sibling `../R3` project** — `settings.gradle.kts` includes `includeBuild("../R3")` to provide `R3:R3:1.0`
- **Windows WebView2 Runtime** (optional — only needed for the native WebView2 window; `--browser` works anywhere)
- Gradle wrapper is included (`gradle-9.9.4-bin.zip`)

### Build, Test, and Run with Gradle

```powershell
# Compile TypeScript, build Kotlin, and run unit tests
.\gradlew test

# Build the fat JAR (also copies lib/ and web/ into build/libs/)
.\gradlew jar

# Run directly via Gradle (passes --enable-native-access=ALL-UNNAMED)
.\gradlew run
```

When `.\gradlew jar` finishes, `build/libs/` contains the runnable layout:

```text
build/libs/
├── sandolo.jar
├── lib/          # webview.dll, WebView2Loader.dll
└── web/          # compiled ES modules, HTML, CSS, icons
```

`NativeResources` looks for `lib/` and `web/` next to `sandolo.jar` first (then `src/main/resources/`, `build/resources/main/`, or the working directory), and creates a `.webview/` user-data folder next to `lib/`.

---

## Running It

Run the packaged JAR with `--enable-native-access=ALL-UNNAMED` (needed for JNA on Java 25):

```powershell
java --enable-native-access=ALL-UNNAMED -jar build\libs\sandolo.jar
```

With flags:

```powershell
java --enable-native-access=ALL-UNNAMED -jar build\libs\sandolo.jar `
  --browser `
  --port 8080 `
  --outputs D:\data\venice\outputs `
  --debug
```

| Flag | Default | Description |
|---|---|---|
| `--port <n>` | `0` (random ephemeral port) | Localhost HTTP/WebSocket port |
| `--browser` | off on Windows, on elsewhere | Open in default browser instead of native WebView2 |
| `--outputs <dir>` | `D:\data\venice\outputs` (or `outputs_dir` in `config.json`) | Where generated images, videos, audio, and uploads are saved |
| `--debug` | off | Enable WebView2 developer tools / debug mode |

### Local State Files (`~/.sandolo/`)

| File | Purpose |
|---|---|
| `config.json` | Optional `api_key` override and `outputs_dir` |
| `preferences.json` | Active mode/sub-mode, selected/recent/favorite models, defaults, TTS voices, `maxUsdCap`, `autoCleanupRemote` |
| `session.json` | Notebook cells (keeps last 400) and any in-flight `pendingJob` records |
| `history.txt` | Prompt history (keeps last 500 entries) |
| `models-cache.json` | Cached live catalog, traits, compatibility maps, and image styles |
| `window.json` | Saved Win32 `WINDOWPLACEMENT` bounds for the main and pop-out windows |

All JSON/text state writes go through atomic temp-file replacement so a sudden close won't corrupt your notebook.

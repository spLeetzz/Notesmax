# Notesmax

A fast, distraction-free Markdown writing suite for **Linux Desktop (Qt 6)** and **Android (Jetpack Compose)** with inline AI ghost-text autocomplete, Obsidian-style Collections & Pages, 16 famous dark & light writing themes (the iconic **Swirl Buck** deer backdrop shows on desktop only on themes that opt in with `defaultWallpaper`/`swirlBuck`), offline-first LAN/Tailscale sync with Git-like conflict resolution, bidirectional text + image clipboard sync, and an on-device Android typed-text recovery vault.

> Forked from [omacom-io/omawrite](https://github.com/omacom-io/omawrite). Signature **Swirl Buck** backdrop and Omarchy color palettes sourced from [basecamp/omarchy](https://github.com/basecamp/omarchy) (`0-swirl-buck.jpg` originally created by `@Maxteabag`).

---

## Highlights

### 1. Desktop Markdown Editor (`src/`)
- **Inline AI Ghost-Text Autocomplete** (`Ctrl+,` to configure, 1-click **`AI On` / `AI Off`** toggle pill in the footer):
  - Suggests the next 1–4 words (or completes the current sentence when clearly confident).
  - **Streaming ghost text**: completion requests send `stream: true`, so the ghost preview updates live as tokens arrive; providers that ignore streaming still return a plain JSON reply.
  - **Zero friction controls**:
    - `Tab` or `Right` (at end of line) or **Mouse →** or click ghost text: **Accept**
    - `Ctrl+Right`: **Accept next word**
    - **Mouse ←** or `Esc`: **Dismiss visible suggestion**; **Mouse ←** (with no ghost showing) or `Ctrl+Alt+Z`: **Undo last accepted AI suggestion** (within 8s; repeated `Ctrl+Right` word accepts accumulate into one undoable chunk)
    - `Ctrl+Space`: **Force trigger**
  - **Dynamic ghost pill**: when a suggestion cannot sit inline, a pill under the cursor shows the remaining text with a hint that switches between `Tab / →` at line end and `Tab / Ctrl+→` mid-line.
  - **Latency latch**: if a request takes over 1.5s, automatic suggestions pause and the footer shows **AI paused - slow model** (`Ctrl+Space` still works); a fast manual request, or changing AI settings, clears the latch.
  - **OpenAI-compatible providers**: SubQ (`https://api.subq.ai/v1`), OpenAI, OpenRouter, Groq, Cerebras, Together, Fireworks, DeepSeek, xAI, Mistral, Gemini, Ollama, LM Studio, or any custom base URL.
  - **Smart `/models` capability discovery + reasoning-mode selector**: Fetches `/models` on demand (**Fetch /models**) and refreshes every 30 minutes in the background; discovers each model's supported reasoning efforts. AI settings offer a **Reasoning Effort** selector (`auto | none | minimal | low | medium | high | xhigh`): `auto` sends the lowest discovered level (or omits `reasoning_effort` entirely when none is advertised), `none` omits it, and an explicit level sends that level; the dialog shows the **effective effort** that will be used, and a provider rejection retries once without `reasoning_effort`. Never sends `temperature`, `max_tokens`, or `stop`.
  - **ASD-STE100 style**: Compact Simplified Technical English system prompt, zero em dashes (`—`) or en dashes (`–`), automatic leading-space spacing fix, and a live **Context Window slider (`50–4000` tokens, default `400`)**.
- **Tabs, breadcrumbs & back/forward**: a tab strip with close buttons (`Ctrl+Tab`/`Ctrl+Shift+Tab` to switch, `Ctrl+W` to close), a `Collection › Page` breadcrumb beside the tabs, and `‹`/`›` buttons (`Alt+Left`/`Alt+Right`) to walk page history.
- **Source-morphing Markdown editor + rendered Preview**: the editor keeps the raw source visible and styles it in place (`MarkdownHighlighter`: headings, `#tags`, `[[wikilinks]]`, `- [ ]` tasks). A separate read-only **Preview** (`Ctrl+Shift+P` or the footer Preview button) renders Qt's Markdown subset (`TextEdit.MarkdownText`, fed live from the editor text) in place of the raw source. Click a checkbox to toggle the task, click a wikilink to open that page, and click a tag to open the sidebar filtered by it. Typing `[[` opens a local completion popup (up to 8 matching page titles; `↑`/`↓`, then `Enter`/`Tab` or click to insert `[[Title]]`, `Esc` to dismiss).
- **Quick Ask selection palette**: select text in the editor to get **Rewrite / Shorten / Expand / Fix** presets or a custom **Ask:** prompt; the result can be **Replace**d, **Insert**ed after the selection, or **Copy**ied to the clipboard.
- **Collections & Pages Sidebar** (`Ctrl+\`): Plain Markdown files stored cleanly under `~/Documents/Notesmax/<Collection>/<Page>.md`, with context sections under the tree: **Recent**, **Tags** (click a tag to filter by it), **Backlinks**, **Outgoing Links**, **History**, and **Outline** (click a heading to jump to it).
  - **Ranked full-text filter**: typing in the sidebar filter switches the tree to ranked results (title > tag > path > body, newest first on ties) with a matched-in label and snippet; click a result to open it.
  - **History restore**: the History section lists page versions (date + size; hovering previews a version); **Restore** reloads that version (save or discard unsaved changes first).
- **Phone Sync & QR Pairing** (`Ctrl+Shift+Y`): Scannable QR code + 6-character manual LAN pairing code + device revocation. AI-key sharing is **off by default** and **one-shot**: only if you explicitly turn on the dialog's **Share AI Key** toggle before pairing is the desktop AI config included once in that pairing response (and the opt-in flag is then cleared); there is no standing endpoint to fetch the AI config after pairing. Sync traffic is **plaintext HTTP by default** (the daemon does not encrypt by default) - TLS only when both `NOTESMAX_TLS_CERT` and `NOTESMAX_TLS_KEY` are set (see §3); running it over your own Tailscale/private network is separate from the daemon's own transport.

### 2. Famous Themes & Swirl Buck Backdrop (Desktop + Android)
Switch themes instantly with the footer **Theme button** (`◐` / `Ctrl+Shift+T` on desktop, `◐` in the Android top bar or Settings). Both desktop and Android share the exact same 16 curated presets plus a toggleable **Swirl Buck Deer Backdrop** (`Deer: On / Off`). On desktop the backdrop layer only renders on themes whose `defaultWallpaper`/`swirlBuck` is set (the Swirl Buck and Tokyo Night presets, or a user theme that sets it) while the toggle is on, and the toggle is your persistent preference across theme switches - a preset's default applies only until your first manual toggle. Android instead applies each preset's `defaultWallpaper` when the theme is picked:

| Dark Themes | Light Themes | Auto |
|---|---|---|
| **Swirl Buck** *(Default — charcoal veil over Omarchy's Swirl Buck deer)* | **Flexoki Paper** *(Steph Ango / Omarchy)* | **System Auto** *(OS / Omarchy `colors.toml`)* |
| **Tokyo Night** *(Omarchy + Swirl Buck)* | **Rosé Pine Dawn** *(Omarchy)* | |
| **Ristretto** *(Omarchy)* | **Catppuccin Latte** *(Omarchy)* | |
| **Matte Black** *(Omarchy)* | **iA Writer Light** | |
| **Catppuccin Mocha** *(Omarchy)* | **Sepia Paper** *(Bear / Solarized Light)* | |
| **Everforest** *(Omarchy)* | | |
| **Gruvbox Dark** *(Omarchy)* | | |
| **Nord** *(Omarchy)* | | |
| **Kanagawa** *(Omarchy)* | | |
| **Obsidian Minimal** | | |

> **User themes (desktop):** the theme picker's **Import theme…** button loads a `*.json` theme file. Required fields: `id`, `name`, and `category` (`dark`/`light`/`auto`). Optional: `dark` (bool) and the colours `background`, `foreground`, `accent`, `panel`, `selection`, `selectionForeground` - omitted colours fall back to the System preset, while an invalid colour rejects the file - plus `defaultWallpaper`/`wallpaper`/`swirlBuck` (bool) for the deer backdrop. Valid files are copied into the `themes/` directory under the app's config location (`QStandardPaths::AppConfigLocation`); a user theme carrying a built-in's `id` replaces that preset, and the rest appear marked **User**.

### 3. 24/7 Local Sync & Clipboard Daemon (`sync-daemon/`)
- Lightweight zero-dependency **Bun** HTTP server running locally on port `47821` (auto-starts on boot via `systemd --user` `notesmax-sync.service`).
- **Offline-first sync with Git-like conflicts**: Edit offline on PC and phone; if both devices edit the same page before reconnecting, the server returns HTTP `409 Conflict` and Android lets you **Keep Phone**, **Keep Desktop**, or **Edit Merged** (`<<<<<<< Phone / ======= / >>>>>>> Desktop`).
- **Pluggable Bidirectional Clipboard Sync (Text + Images)**: Implemented behind a clean `ClipboardProvider` interface (`auto | cliphist | wayland | memory`). Phone→PC pushes and PC→phone pulls are both supported; caps are 512 KiB for text and 12 MiB for images on the phone/daemon clipboard paths (the daemon also rejects clipboard request bodies over 20 MiB). On Hyprland/Wayland with `cliphist`, items copied on your phone land directly in your Wayland clipboard **and** `Super + V` clipboard history — including screenshots and images.
- **Clipboard persistence**: the latest clipboard item (text or image) is persisted to `<vault>/.notesmax-sync/clipboard.json` and restored on daemon startup, so it survives restarts without being re-pushed.
- **Version history & restore API**: every page overwrite, delete, or restore first stores the outgoing version. Retention keeps the newest 10 versions, then thins older ones (at least 60s apart within 24h of the newest version, at least 24h apart beyond that), capped at 200 versions per page. Authenticated `GET /api/page/history?path=...` lists a page's versions and `POST /api/page/restore` restores one by `versionId` (`409` if the page changed since `baseSha256`).
- **Runtime reconciler**: at startup and every 5s by default (`NOTESMAX_RECONCILE_MS`; `0` disables the periodic pass, leaving only the startup pass) the daemon reconciles its manifest with pages edited, deleted, or renamed directly on disk, minting tombstones for external deletes so phones do not resurrect them.
- **Transport & pairing guards**: sync is **plaintext HTTP by default** — the daemon does not encrypt by default. Set **both** `NOTESMAX_TLS_CERT` and `NOTESMAX_TLS_KEY` to serve HTTPS instead (discovered URLs then use `https://`); setting only one of them, or unreadable/unparseable files, is **fail-closed**: the daemon errors at startup instead of downgrading to plain HTTP. Pairing locks an IP out for 60s after 5 failed attempts (`429`). The loopback-only `/local/*` admin routes additionally require a loopback `Host` header (`localhost`, `127.0.0.1`, or `::1` only), reject cross-site `Origin`/`Sec-Fetch-Site` requests, and require `Content-Type: application/json` on POSTs.

### 4. Native Android App (`android/`)
Built completely on GitHub Actions (zero Java/Android SDK required on your workstation):
- **Monochrome Obsidian / Notesmax Compose UI** with all 16 dark & light themes and the Swirl Buck backdrop.
- **Collections, Pages, Offline SQLite Cache & Git-Like Conflict Resolver**.
- **QR Code & Manual LAN Pairing** (CameraX + ZXing core, no Google Play Services required).
- **Cleartext HTTP scope (Android)**: the base config forbids cleartext traffic; the only cleartext domains allowed are `127.0.0.1`, `localhost`, `192.168.1.10`, and `100.92.221.0` (`includeSubdomains="false"`). Limitation: those last two IPs are hardcoded, so a daemon at a different LAN/Tailscale IP is not reachable over cleartext HTTP without editing that config (and rebuilding) or using HTTPS.
- **Cursor-accurate editor**: the page editor keeps a `TextFieldValue` so cursor and selection survive typing, and saves 600ms after you stop typing. Accepting a suggestion splices it in at the cursor/selection (not appended at the end), then the next suggestion is requested.
- **In-app AI Autocomplete Bar**: Swipe → to accept, Swipe ← to undo or dismiss. AI settings include reasoning-mode chips (`auto`/`none`/`minimal`/`low`/`medium`/`high`); `auto` uses the lowest effort discovered from `/models`, and `none` omits `reasoning_effort`.
- **Gboard-Friendly Floating Smart Pill** (Android Accessibility overlay — keep Gboard's swipe typing & autocorrect!):
  - Swipe → / tap pill to accept AI suggestions in any app
  - Swipe ← pill to undo accepted AI or dismiss
  - The pill chip label is dynamic: it shows a suggestion preview, a "Swipe left to undo" hint after an accept, or a loading state
  - 1-tap amber **`↩ Restore`** pill whenever you accidentally delete text (cleared/sent text is vaulted as CLEARED, not offered for restore)
  - Draggable `⋮` grip to position right above Gboard
- **Meaningful On-Device Typed Text Vault**: Local-only SQLite recorder (**record-everything mode**, active once you enable the Android accessibility service) grouped by `(app, screen, 3-minute session)`: every distinct typed-text state in non-password editable fields across apps is kept as an immutable snapshot when you pause, switch field/app, or open Notesmax, while password fields are always skipped. Fields are tracked by identity (package + window + view id + class + screen title, deliberately no screen bounds), flushing state when the field changes. Backspace deletions are coalesced and stored as recoverable **DELETED** entries; a field cleared or sent wholesale is stored separately as **CLEARED** and is never offered for restore. Unpinned quotas are per kind: drafts 1200, deleted 500, cleared 300. Search, copy, pin, or save any recovered snippet straight into a Notesmax page.
- **Background Auto-Connect Service**: Starts on boot, auto-connects over LAN or Tailscale, and syncs notes + bidirectional text & image clipboard automatically. Clips Android flags as sensitive (for example from password managers) are never pushed off-device, and Settings has a **Send clipboard to PC now** button for immediate pushes from the foreground app.

---

## Download Android APK (GitHub Actions)

Every push to `main` automatically runs Android unit tests and builds both Debug and Release APKs in **GitHub Actions → `Build Android APK`**:

1. Open the repository's **Actions** tab → latest green **Build Android APK** run.
2. Download `notesmax-android-debug-apk` (ready to sideload directly) or `notesmax-android-release-apk`.
3. Install the APK on your Android phone.
4. On desktop Notesmax, press `Ctrl+Shift+Y` to show the QR code & 6-character LAN code and pair in one scan.
5. (Optional) In Android Settings → Accessibility → enable **Notesmax** to activate the Gboard Floating AI Pill and On-Device Text Recovery Vault.

**Signing (CI builds):** the workflow caches a stable keystore (`android/notesmax.keystore`, cache key `notesmax-stable-signing-key-v1`) and generates it only on a cache miss, so successive CI builds share the same signing fingerprint and each new APK installs as an update over the previous CI build; if the cache is evicted the key regenerates and a one-off uninstall/reinstall is needed. The signing/keystore passwords are currently hardcoded in `.github/workflows/build-android.yml`; maintainers should rotate them into repository secrets.

---

## Desktop Shortcuts

| Shortcut | Action |
|---|---|
| `Tab` / `Right` / `Mouse →` | Accept AI suggestion |
| `Ctrl+Right` | Accept next AI word |
| `Mouse ←` / `Esc` | Dismiss suggestion |
| `Ctrl+Alt+Z` | Undo last accepted AI suggestion (accumulated word-step accepts included) |
| `Ctrl+Space` | Trigger AI suggestion |
| `Ctrl+,` | AI Autocomplete Settings |
| `Ctrl+\` | Toggle Collections & Pages sidebar |
| `Ctrl+Tab` / `Ctrl+Shift+Tab` | Next / previous tab |
| `Ctrl+W` | Close tab |
| `Alt+Left` / `Alt+Right` | Back / forward |
| `Ctrl+Shift+T` | Open Themes & Backdrop picker |
| `Ctrl+Shift+Y` | Open Phone Sync & QR dialog |
| `Ctrl+Shift+P` | Toggle Preview |
| `Ctrl+S` / `Ctrl+Shift+S` | Save / Save As |
| `Ctrl+O` / `Ctrl+N` / `Ctrl+P` | Open / New Window / Print |
| `Ctrl+F` / `Ctrl+H` | Find / Find & Replace |
| `Ctrl+B` / `Ctrl+I` / `Ctrl+Shift+X` / `Ctrl+K` | Bold / Italic / Strikethrough / Link |
| `Ctrl+=` / `Ctrl+-` / `Ctrl+0` | Zoom text size |
| `F1` / `Ctrl+?` | Controls & Shortcuts reference |

---

## Local Build & Services

### Desktop App (Linux / Qt 6)
Requirements: `qt6-base`, `qt6-declarative`, `xdg-desktop-portal`, `cmake`, `make`, and a C++17 compiler.

```sh
./bin/test
./bin/build
./build/notesmax
```

### Local Sync & Clipboard Daemon (Bun)
```sh
bun test sync-daemon/server.test.ts
./bin/install-sync-service
```

---

## Credits & Licenses
- Desktop base: [omacom-io/omawrite](https://github.com/omacom-io/omawrite) (MIT)
- Font: IBM Plex Mono (`fonts/OFL.txt`, SIL OFL 1.1)
- Themes & Swirl Buck backdrop: [basecamp/omarchy](https://github.com/basecamp/omarchy) (MIT) and `@Maxteabag`

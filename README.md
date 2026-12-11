# Notesmax

A fast, distraction-free Markdown writing suite for **Linux Desktop (Qt 6)** and **Android (Jetpack Compose)** with inline AI ghost-text autocomplete, Obsidian-style Collections & Pages, 16 famous dark & light writing themes (including the iconic **Swirl Buck** deer backdrop), offline-first LAN/Tailscale sync with Git-like conflict resolution, bidirectional text + image clipboard sync, and an on-device Android typed-text recovery vault.

> Forked from [omacom-io/omawrite](https://github.com/omacom-io/omawrite). Signature **Swirl Buck** backdrop and Omarchy color palettes sourced from [basecamp/omarchy](https://github.com/basecamp/omarchy) (`0-swirl-buck.jpg` originally created by `@Maxteabag`).

---

## Highlights

### 1. Desktop Markdown Editor (`src/`)
- **Inline AI Ghost-Text Autocomplete** (`Ctrl+,` to configure, 1-click **`AI On` / `AI Off`** toggle pill in the footer):
  - Suggests the next 1–4 words (or completes the current sentence when clearly confident).
  - **Zero friction controls**:
    - `Tab` or `Right` (at end of line) or **Mouse →** or click ghost text: **Accept**
    - `Ctrl+Right`: **Accept next word**
    - **Mouse ←** or `Esc`: **Dismiss visible suggestion**, or **Undo last accepted AI suggestion** (within 8s)
    - `Ctrl+Space`: **Force trigger**
  - **OpenAI-compatible providers**: SubQ (`https://api.subq.ai/v1`), OpenAI, OpenRouter, Groq, Cerebras, Together, Fireworks, DeepSeek, xAI, Mistral, Gemini, Ollama, LM Studio, or any custom base URL.
  - **Smart `/models` capability discovery**: Fetches `/models` on demand (**Force Refresh**) and refreshes periodically in the background; automatically discovers each model's supported reasoning efforts and sends the **lowest allowed** level (or omits `reasoning_effort` entirely when none is advertised). Never sends `temperature`, `max_tokens`, or `stop`.
  - **ASD-STE100 style**: Compact Simplified Technical English system prompt, zero em dashes (`—`) or en dashes (`–`), automatic leading-space spacing fix, and a live **Context Window slider (`50–4000` tokens, default `400`)**.
- **Collections & Pages Sidebar** (`Ctrl+\`): Plain Markdown files stored cleanly under `~/Documents/Notesmax/<Collection>/<Page>.md`.
- **Phone Sync & QR Pairing** (`Ctrl+Shift+Y`): Scannable QR code + 6-character manual LAN pairing code + optional encrypted AI key sharing + device revocation.

### 2. Famous Themes & Swirl Buck Backdrop (Desktop + Android)
Switch themes instantly with the footer **Theme button** (`◐` / `Ctrl+Shift+T` on desktop, `◐` in the Android top bar or Settings). Both desktop and Android share the exact same 16 curated presets plus a toggleable **Swirl Buck Deer Backdrop** (`Deer: On / Off`):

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

### 3. 24/7 Local Sync & Clipboard Daemon (`sync-daemon/`)
- Lightweight zero-dependency **Bun** HTTP server running locally on port `47821` (auto-starts on boot via `systemd --user` `notesmax-sync.service`).
- **Offline-first sync with Git-like conflicts**: Edit offline on PC and phone; if both devices edit the same page before reconnecting, the server returns HTTP `409 Conflict` and Android lets you **Keep Phone**, **Keep Desktop**, or **Edit Merged** (`<<<<<<< Phone / ======= / >>>>>>> Desktop`).
- **Pluggable Bidirectional Clipboard Sync (Text + Images)**: Implemented behind a clean `ClipboardProvider` interface (`auto | cliphist | wayland | memory`). On Hyprland/Wayland with `cliphist`, items copied on your phone land directly in your Wayland clipboard **and** `Super + V` clipboard history — including screenshots and images.

### 4. Native Android App (`android/`)
Built completely on GitHub Actions (zero Java/Android SDK required on your workstation):
- **Monochrome Obsidian / Notesmax Compose UI** with all 16 dark & light themes and the Swirl Buck backdrop.
- **Collections, Pages, Offline SQLite Cache & Git-Like Conflict Resolver**.
- **QR Code & Manual LAN Pairing** (CameraX + ZXing core, no Google Play Services required).
- **In-app AI Autocomplete Bar**: Swipe → to accept, Swipe ← to undo or dismiss.
- **Gboard-Friendly Floating Smart Pill** (Android Accessibility overlay — keep Gboard's swipe typing & autocorrect!):
  - Swipe → / tap pill to accept AI suggestions in any app
  - Swipe ← pill to undo accepted AI or dismiss
  - 1-tap amber **`↩ Restore`** pill whenever you accidentally delete or clear text
  - Draggable `⋮` grip to position right above Gboard
- **Meaningful On-Device Typed Text Vault**: Local-only SQLite recorder grouped by `(app, screen, 3-minute session)` that captures deleted text spans and bulk clears while automatically skipping password fields. Search, copy, pin, or save any recovered snippet straight into a Notesmax page.
- **Background Auto-Connect Service**: Starts on boot, auto-connects over LAN or Tailscale, and syncs notes + bidirectional text & image clipboard automatically.

---

## Download Android APK (GitHub Actions)

Every push to `main` automatically runs Android unit tests and builds both Debug and Release APKs in **GitHub Actions → `Build Android APK`**:

1. Open the repository's **Actions** tab → latest green **Build Android APK** run.
2. Download `notesmax-android-debug-apk` (ready to sideload directly) or `notesmax-android-release-apk`.
3. Install the APK on your Android phone.
4. On desktop Notesmax, press `Ctrl+Shift+Y` to show the QR code & 6-character LAN code and pair in one scan.
5. (Optional) In Android Settings → Accessibility → enable **Notesmax** to activate the Gboard Floating AI Pill and On-Device Text Recovery Vault.

---

## Desktop Shortcuts

| Shortcut | Action |
|---|---|
| `Tab` / `Right` / `Mouse →` | Accept AI suggestion |
| `Ctrl+Right` | Accept next AI word |
| `Mouse ←` / `Esc` | Dismiss suggestion / Undo last AI accept |
| `Ctrl+Space` | Trigger AI suggestion |
| `Ctrl+,` | AI Autocomplete Settings |
| `Ctrl+\` | Toggle Collections & Pages sidebar |
| `Ctrl+Shift+T` | Open Themes & Backdrop picker |
| `Ctrl+Shift+Y` | Open Phone Sync & QR dialog |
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

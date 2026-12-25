# notesmex

A fast, distraction-free Markdown writing suite for **Linux Desktop (Qt 6)** and **Android (Jetpack Compose)** with inline AI ghost-text autocomplete, Obsidian-style Collections & Pages, 16 famous dark & light writing themes (the iconic **Swirl Buck** deer backdrop is toggleable on both platforms; on desktop it renders only on themes that opt in with `defaultWallpaper`/`swirlBuck`, while on Android each preset's `defaultWallpaper` merely sets the toggle when the theme is picked), offline-first LAN/Tailscale sync with Git-like conflict resolution, bidirectional text + image clipboard sync, and an on-device Android typed-text recovery vault.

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
- **Quick switcher palette** (`Ctrl+Shift+O` to toggle): with an empty query it lists recent pages; typing filters pages by title, tag, path, or body (rows show a matched-in label and a snippet or path). `↑`/`↓` (or `Shift+Tab`) move through results, `Enter`/`Tab` (or click) opens the selected page, and `Esc` closes the palette (`Ctrl+Shift+O` toggles it closed too).
- **Collections & Pages Sidebar** (`Ctrl+\`): Plain Markdown files stored cleanly under `~/Documents/notesmex/<Collection>/<Page>.md`, with context sections under the tree: **Recent**, **Tags** (click a tag to filter by it), **Backlinks**, **Outgoing Links**, **History**, and **Outline** (click a heading to jump to it). With the sidebar tree focused, `↑`/`↓` moves between pages (skipping folder/collection headers and new-page rows), `Home`/`End` jumps to the first/last page, and `Enter` opens the selected page.
  - **Nested folders**: pages may also live under subfolders at `~/Documents/notesmex/<Collection>[/<Folder>...]/<Page>.md` (a collection plus up to 6 folders plus the file, 8 path segments maximum; deeper on-disk files are not indexed). The desktop sidebar shows these as collapsible, depth-indented folder rows, and Android groups pages under `Collection/Folder` headers and shows the folder prefix in each row's path label.
  - **Ranked full-text filter**: typing in the sidebar filter switches the tree to ranked results (title > tag > path > body, newest first on ties) with a matched-in label and snippet; click a result to open it.
  - **History restore**: the History section lists page versions (date + size; hovering previews a version); **Restore** reloads that version (save or discard unsaved changes first).
- **Graph view** (`Ctrl+Shift+G` to toggle, or the footer **Graph** button): shows pages as nodes connected by the links between them, with the current page highlighted; click a node to open that page.
- **Phone Sync & QR Pairing** (`Ctrl+Shift+Y`): Scannable QR code + 6-character manual LAN pairing code + device revocation. AI-key sharing is **off by default** and **one-shot**: only if you explicitly turn on the dialog's **Share AI Key** toggle before pairing is the desktop AI config included once in that pairing response (and the opt-in flag is then cleared); there is no standing endpoint to fetch the AI config after pairing. Sync traffic is **plaintext HTTP by default** (the daemon does not encrypt by default) - TLS only when both `NOTESMEX_TLS_CERT` and `NOTESMEX_TLS_KEY` are set (see §3); running it over your own Tailscale/private network is separate from the daemon's own transport.

### 2. Famous Themes & Swirl Buck Backdrop (Desktop + Android)
Switch themes instantly with the footer **Theme button** (`◐` / `Ctrl+Shift+T` on desktop, `◐` in the Android top bar or Settings). Both desktop and Android share the exact same 16 curated presets plus a toggleable **Swirl Buck Deer Backdrop** (a switch labelled **Swirl Buck Deer Backdrop** on Android). On desktop the backdrop layer only renders on themes whose `defaultWallpaper`/`swirlBuck` is set (the Swirl Buck and Tokyo Night presets, or a user theme that sets it) while the toggle is on, and the toggle is your persistent preference across theme switches - a preset's default applies only until your first manual toggle. Android instead applies each preset's `defaultWallpaper` when the theme is picked:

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
- Lightweight zero-dependency **Bun** HTTP server running locally on port `47821` (auto-starts on boot via `systemd --user` `notesmex-sync.service`).
- **Offline-first sync with Git-like conflicts**: Edit offline on PC and phone; if both devices edit the same page before reconnecting, the server returns HTTP `409 Conflict` and Android lets you **Keep Phone**, **Keep Desktop**, or **Edit Merged** (`<<<<<<< Phone / ======= / >>>>>>> Desktop`).
- **Pluggable Bidirectional Clipboard Sync (Text + Images)**: Implemented behind a clean `ClipboardProvider` interface (`auto | cliphist | wayland | memory`). Phone→PC pushes and PC→phone pulls are both supported; caps are 512 KiB for text and 12 MiB for images on the phone/daemon clipboard paths (the daemon also rejects clipboard request bodies over 20 MiB). On Hyprland/Wayland with `cliphist`, items copied on your phone land directly in your Wayland clipboard **and** `Super + V` clipboard history — including screenshots and images.
- **Clipboard persistence**: the latest clipboard item (text or image) is persisted to `<vault>/.notesmex-sync/clipboard.json` and restored on daemon startup, so it survives restarts without being re-pushed.
- **Version history & restore API**: every page overwrite, delete, or restore first stores the outgoing version. Retention keeps the newest 10 versions, then thins older ones (at least 60s apart within 24h of the newest version, at least 24h apart beyond that), capped at 200 versions per page. Authenticated `GET /api/page/history?path=...` lists a page's versions and `POST /api/page/restore` restores one by `versionId` (`409` if the page changed since `baseSha256`).
- **Runtime reconciler**: at startup and every 5s by default (`NOTESMEX_RECONCILE_MS`; `0` disables the periodic pass, leaving only the startup pass) the daemon reconciles its manifest with pages edited, deleted, or renamed directly on disk, minting tombstones for external deletes so phones do not resurrect them.
- **Transport & pairing guards**: sync is **plaintext HTTP by default** — the daemon does not encrypt by default. Set **both** `NOTESMEX_TLS_CERT` and `NOTESMEX_TLS_KEY` to serve HTTPS instead (discovered URLs then use `https://`); setting only one of them, or unreadable/unparseable files, is **fail-closed**: the daemon errors at startup instead of downgrading to plain HTTP. Pairing locks an IP out for 60s after 5 failed attempts (`429`). The loopback-only `/local/*` admin routes additionally require a loopback `Host` header (`localhost`, `127.0.0.1`, or `::1` only), reject cross-site `Origin`/`Sec-Fetch-Site` requests, and require `Content-Type: application/json` on POSTs.

### 4. Native Android App (`android/`)
Built completely on GitHub Actions (zero Java/Android SDK required on your workstation):
- **Monochrome Obsidian / notesmex Compose UI** with all 16 dark & light themes and the Swirl Buck backdrop.
- **Collections, Pages, Offline SQLite Cache & Git-Like Conflict Resolver**.
- **QR Code & Manual LAN Pairing** (CameraX + ZXing core, no Google Play Services required).
- **Cleartext HTTP scope (Android)**: the base config forbids cleartext traffic; the only cleartext domains allowed are `127.0.0.1`, `localhost`, and `192.168.1.10` (`includeSubdomains="false"`). Limitation: the only hardcoded LAN address is `192.168.1.10` and no Tailscale address is allowlisted, so a daemon at any other LAN or Tailscale IP/hostname is not reachable over cleartext HTTP without editing that config (and rebuilding) or using HTTPS.
- **Cursor-accurate editor**: the page editor keeps a `TextFieldValue` so cursor and selection survive typing, and persists every keystroke to SQLite immediately (a 600ms debounce also flushes, and pause/back flush on exit). Accepting a suggestion splices it in at the cursor/selection (not appended at the end), then the next suggestion is requested.
- **In-app AI Autocomplete Bar**: Swipe → to accept, Swipe ← to undo or dismiss. AI settings include reasoning-mode chips (`auto`/`none`/`minimal`/`low`/`medium`/`high`/`xhigh`); `auto` uses the lowest effort discovered from `/models`, and `none` omits `reasoning_effort`.
- **Gboard-Friendly Floating Smart Pill** (Android Accessibility overlay — keep Gboard's swipe typing & autocorrect!):
  - Swipe → / tap pill to accept a finished AI suggestion in a supported app's editable, non-password field (only when AI is configured and the suggestion belongs to the current field and caret)
  - Swipe ← pill to undo the last accepted AI suggestion (same field, within 8s, text unchanged since) or dismiss the current suggestion
  - The pill chip label is dynamic: it shows a suggestion preview, a "Swipe left to undo" hint after an accept, or a loading state
  - 1-tap amber **`↩ …`** pill (showing a preview of the deleted text) whenever a deletion is armed for restore in the current field (cleared/sent text is vaulted as CLEARED, not offered for restore; a restore is only armed while you stay in the field the text was deleted from)
  - Draggable `⋮` grip to position right above Gboard
- **Meaningful On-Device Typed Text Vault**: Local-only SQLite recorder (**record-everything mode**, active once you enable the Android accessibility service): recorded as individual immutable snapshots per field (a typing gap over 3 minutes flushes the previous burst, but snapshots are not grouped into sessions) — each typing burst's final text in non-password editable fields is kept as an immutable snapshot when you pause (~1.4s), switch field/app, or open notesmex — except in password fields, in banking/OTP/password-manager apps (built-in plus your Settings exclusion list), and inside notesmex itself; identical text re-flushed for the same app within 5 minutes is de-duplicated. Fields are tracked by identity (`package + window + view id + class + screen title`, plus a hint/content-description or coarse 200px-bounds disambiguator only when the view has no id), flushing state when the field changes. Backspace deletions are coalesced and stored as recoverable **DELETED** entries; a field cleared or sent wholesale is stored separately as **CLEARED** and is never offered for restore. Unpinned entries are pruned per kind toward drafts 1200, deleted 500, cleared 300 (pruning starts 50 entries past a cap; pinned entries are never pruned, and entries of 80+ characters are exempt unless over 30 days old). Search, copy, pin, or save any recovered snippet straight into a notesmex page.
- **Background Auto-Connect Service**: Starts on boot, auto-connects to the paired desktop over LAN or Tailscale (cleartext HTTP only reaches the allowlisted addresses in the config above; other LAN/Tailscale addresses need HTTPS), and syncs notes + bidirectional text & image clipboard automatically. Clips Android flags as sensitive (for example from password managers) are never pushed off-device, and Settings has a **Send clipboard to PC now** button for immediate pushes from the foreground app.

---

## Download Android APK (GitHub Actions)

Every push to `main`/`master` (or a manual **workflow_dispatch** run) automatically runs Android unit tests and builds both Debug and Release APKs in **GitHub Actions → `Build Android APK`**. Artifacts are retained for **30 days**. Tagged releases instead appear on the repository's **Releases** page — prefer that page over hunting through Actions runs; untagged builds are not Releases and remain Actions artifacts only (see [Cutting a release](#cutting-a-release-maintainers) below).

Artifact names carry a **run-number suffix** (`<run>` is the GitHub Actions run number, which increases with every run), so there is no fixed unsuffixed name to download. From the latest green run, download:

- `notesmex-android-release-apk-<run>` — the release APK to sideload (GitHub serves it as a zip; unzip it to get the `.apk`).
- `notesmex-android-release-sha256sums-<run>` — contains `SHA256SUMS.txt`, the SHA-256 checksum of the release APK only.
- `notesmex-android-debug-apk-<run>` — the debug build, ready to sideload directly. No checksum artifact is published for the debug APK; use the release artifacts above if you want a verifiable download.

To verify the release APK, unzip both release artifacts into the **same directory** (the checksum file lists the APK by basename only), then run:

```sh
sha256sum -c SHA256SUMS.txt
```

which should report `OK` for the APK. The checksum is computed in the workflow before the artifacts are uploaded, so a failed checksum fails the build instead of publishing an unverifiable artifact.

**Which build is this?** CI builds set `versionName` to `0.1.<run>` and `versionCode` to `<run>` (the same run number as the artifact suffix), so e.g. artifact `…-123` is version `0.1.123`. Local (non-CI) builds stay at `0.1.0`.

1. Open the repository's **Actions** tab → latest green **Build Android APK** run.
2. Download `notesmex-android-release-apk-<run>` and `notesmex-android-release-sha256sums-<run>` from that run, unzip both into the same directory, and verify with `sha256sum -c SHA256SUMS.txt` as above.
3. Install the APK on your Android phone. notesmex declares `android.permission.BIND_ACCESSIBILITY_SERVICE` for its accessibility service (`android/app/src/main/AndroidManifest.xml`, line 52), and in markets with Play Protect enhanced fraud protection, Google Play Protect blocks sideloaded apps declaring that permission automatically. The block dialog reads **App blocked to protect your device** and offers only **Got it**, so the install cannot be completed from that dialog. Use one of these routes instead:
   - **Temporarily pause Play Protect:** open Google Play Store → your profile icon → **Play Protect** → settings (gear icon) → turn off **Scan apps with Play Protect** (and any enhanced-protection option shown there). Install the APK, then turn scanning back on if you wish.
   - **Install with `adb`:** with USB debugging (or wireless debugging) enabled and the phone connected, run `adb install <path-to-apk>` from a computer. This installs the APK without the on-device Play Protect block dialog.
4. On desktop notesmex, press `Ctrl+Shift+Y` to show the QR code & 6-character LAN code and pair in one scan.
5. (Optional) Enable **notesmex** under Android Settings → Accessibility to activate the Gboard Floating AI Pill and On-Device Text Recovery Vault. On Android 13+, that accessibility toggle is greyed out for sideloaded apps until restricted settings are allowed. The **Allow restricted settings** entry in App info stays hidden until you have triggered the restriction dialog, so work in this order: go to Settings → Accessibility → notesmex and tap the greyed-out toggle once (a **Restricted setting** dialog appears; dismiss it), then open Settings → Apps → notesmex, tap the **⋮** menu at the top of App info, and select **Allow restricted settings**. Enter your lock-screen PIN, pattern, password, or biometric if prompted, return to Accessibility, and enable the toggle.

**Signing (CI builds):** the workflow caches a stable keystore (`android/notesmax.keystore`, cache key `notesmax-stable-signing-key-v1`) and generates it only on a cache miss, so successive CI builds share the same signing fingerprint and each new APK installs as an update over the previous CI build. The current CI release signing certificate SHA-256 fingerprint is `2f338a88b0189ecf72e0bf0347060ad10569e7f3fe9a9c171ee61aca97d62248`. If the cache is evicted the key regenerates with a new fingerprint, Android then refuses to install over the old build, and a one-time uninstall/reinstall is needed. The signing/keystore passwords are currently hardcoded in `.github/workflows/build-android.yml`; maintainers should rotate them into repository secrets.

### Cutting a release (maintainers)

```sh
git tag vX.Y.Z
git push origin vX.Y.Z
```

Pushing a `v*` tag triggers the workflow's `release` job only: `build-apk` is guarded off tag refs (`if: ${{ !startsWith(github.ref, 'refs/tags/') }}`), so a tag push does not double-build. The `release` job (the only job granted `contents: write`) checks out the tag, builds only the release APK (`gradle assembleRelease`), computes `SHA256SUMS.txt` before publishing (a failed checksum fails the job), then publishes a GitHub Release titled with the tag name, with generated notes, containing the release APK and `SHA256SUMS.txt` (basename entries, as above). Re-running the job for an existing release re-uploads those assets with `--clobber` instead of failing.

To verify a published release, download its assets and check the checksum:

```sh
gh release download vX.Y.Z --pattern '*.apk' --pattern 'SHA256SUMS.txt' --dir /tmp/notesmex-release
cd /tmp/notesmex-release && sha256sum -c SHA256SUMS.txt
```

The `release` job uploads no Actions artifacts, so there is no Actions-artifact fallback for a tag build — tagged builds are verified from the Releases page as above. The Actions artifacts described earlier remain the fallback for untagged `main`/`master` and manual branch builds.

Known limitations and dependencies:

- **Version does not follow the tag.** The release job sets `CI_RUN_NUMBER` to the workflow run number (`github.run_number`), not to anything derived from the tag, and Gradle maps that to `versionName = 0.1.<run>` / `versionCode = <run>`. The tag name is the Release title only; the APK inside may still report e.g. `0.1.123` for a `vX.Y.Z` tag.
- **Signing depends on the Actions cache.** The release job restores the same stable keystore as `build-apk` (same path and cache key `notesmax-stable-signing-key-v1`), generating a new one only on a cache miss, so a published release APK installs over CI builds signed with it. If that cache is evicted the key regenerates with a new fingerprint and a one-time uninstall/reinstall is needed, as for CI builds above.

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
| `Ctrl+Shift+O` | Toggle quick switcher palette |
| `↑` / `↓` / `Shift+Tab` in quick switcher | Previous / next palette result |
| `Enter` / `Tab` in quick switcher | Open selected page |
| `Esc` in quick switcher | Close quick switcher |
| `↑` / `↓` in sidebar tree (focused) | Previous / next page (skips folder/collection headers and new-page rows) |
| `Home` / `End` in sidebar tree (focused) | First / last page |
| `Enter` in sidebar tree (focused) | Open selected page |
| `Ctrl+Shift+G` | Toggle graph view |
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

### Upgrading from Notesmax or Omawrite

The product is now **notesmex**. Nothing is lost on the first launch after upgrading:

- A vault at `~/Documents/Notesmax` or `~/Documents/Omawrite` is renamed to `~/Documents/notesmex` (pages intact).
- Vault sync metadata `.notesmax-sync` or `.omawrite-sync` becomes `.notesmex-sync`.
- Desktop settings (`~/.config/Notesmax/notesmax.conf` or `~/.config/Omacom/omawrite.conf`) move to `~/.config/notesmex/notesmex.conf`.
- `bin/install-sync-service` retires the old `notesmax-sync` / `omawrite-sync` user units and installs `notesmex-sync.service`.
- The Android application id (`com.omacom.omawrite`), on-device database, and CI signing keystore keep their old names so installed copies upgrade in place. The previous `NOTESMAX_*` environment variables are still read as fallbacks for `NOTESMEX_*`.

### Desktop App (Linux / Qt 6)
Package runtime dependencies are `qt6-base` and `qt6-declarative` (see `pkgbuild/PKGBUILD`); building additionally needs `cmake` and a C++17 compiler (plus the usual `make`/`base-devel` tooling on Arch). Bun is only required for the sync daemon below, not for the desktop app. (`xdg-desktop-portal` appears in the CI/test environment in `.github/workflows/test.yml`, not in the package's runtime dependencies.)

Build and run in-tree without installing:

```sh
./bin/test
./bin/build
./build/notesmex
```

To install, use CMake's install rules — for a `/usr` prefix that places the binary at `/usr/bin/notesmex`, the desktop entry at `/usr/share/applications/notesmex.desktop`, and the icon at `/usr/share/icons/hicolor/scalable/apps/notesmex.svg`:

```sh
./bin/build
sudo cmake --install build --prefix /usr   # direct install (writes to /usr)
DESTDIR=/tmp/notesmex-stage cmake --install build --prefix /usr   # staged install instead
```

On Arch, build and install the package in-tree (the `PKGBUILD` lives in `pkgbuild/` inside the checkout and builds the checkout itself, so it must be run from there, not copied out alone):

```sh
cd pkgbuild && makepkg -si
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

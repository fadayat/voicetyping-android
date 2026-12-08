# VoiceTyping Android — Project State & v3.0.0 Rewrite Blueprint

> **Purpose:** Living architectural handoff, root-cause diagnosis, priority roadmap, and recovery log. If a session hits token/quota limits or another agent continues this work, start here and verify against [HARNESS.md](HARNESS.md).

- **Active branch:** `rewrite/v3-core` (branched from `multilingual-v2.1` @ `8760999`)
- **Target version:** `3.1.1` (`versionCode = 16`)
- **Last updated:** 2026-12-08 (Asia/Baku)

---

## 1. Architectural Decision: Why In-Place Core Rewrite (Instead of a Brand-New App)

We evaluated whether to discard the project or fix it in place. Creating a completely new app was rejected because:
1. **Working Security & IME Foundation:** `v2.0+` already established the clean `InputMethodService` architecture (`INTERNET` + `RECORD_AUDIO` only — no overlay, no Accessibility service, no clipboard abuse, no reading existing editor contents), resolving Play Protect / banking-app (Birbank) conflicts.
2. **Continuity for existing installs.** In-place updates require the same application ID and a compatible signer. The public v2.0.2 beta uses `az.fadayat.voicetyping.debug`. The signed v3 release uses `az.fadayat.voicetyping` and a different signer, so it installs alongside the beta with its own settings and Keystore.
3. **Reusable Verified Utilities:** `SecureApiKeyStore`, `EditorSecurity`, `WavEncoder`, Hilt DI scaffolding, Compose Material 3 theme foundation, and Gradle/CI setup are sound.

However, the **audio capture pipeline, Gemini Live & Batch networking, fallback strategy, IME state machine/lifecycle, and IME UI** had deep concurrency, truncation, timeout, and API-schema flaws. Therefore, we keep the outer shell/package/security boundary and **rewrite the core engine, controller, and UI cleanly from scratch**.

---

## 2. Root-Cause Audit of v2.0.2 / v2.1 Failures ("Donur, pis nəticə verir")

| # | Symptom Reported | Exact Root Cause in v2.0.2 / v2.1 | v3.0.0 Fix |
|---|---|---|---|
| **1** | **UI / Session freezes on network stall** | `GeminiTranscriptionRepository` used blocking `call.execute()` in Batch fallback, ignoring coroutine cancellation and stalling IO/teardown up to 20s. | Non-blocking `suspendCancellableCoroutine` around `OkHttpClient.newCall().enqueue()` that calls `call.cancel()` immediately on cancellation. |
| **2** | **Mic lockups (`Audio capture is already active`) & random freezes on fast stop/restart** | `PcmAudioSource.stop()` called `AudioRecord.stop()` synchronously on the Main thread while `AudioRecord.read()` blocked on IO; `sessionJob?.cancel()` did not serialize `AudioRecord.release()`. | Mutex-serialized mic lifecycle (`captureMutex`), single-thread ownership of `AudioRecord.start/stop/release` on IO dispatcher, non-blocking atomic stop/cancel signals, `AudioManager` transient exclusive audio focus, `NoiseSuppressor` + `AutomaticGainControl` when available. |
| **3** | **Random interruption of a new recording** | `VoiceInputMethodService.stopRecording()` spawned an untracked 30s watchdog coroutine without checking `sessionGeneration`. | Single stored `watchdogJob` strictly bound to `sessionGeneration`, cancelled on state exit, cancel, hide, or new session. |
| **4** | **User trapped in `PROCESSING` / stuck at 7-min limit** | `VoiceImeView` disabled the main button in `PROCESSING` (no Cancel button); hitting `MAX_RECORDING_BYTES` ended audio capture without transitioning UI out of `RECORDING`. | Dedicated Cancel button active across `STARTING_MIC`, `RECORDING`, and `PROCESSING`; `CaptureEndReason.MAX_DURATION_REACHED` automatically transitions UI into `PROCESSING`. |
| **5** | **Dead/stale preconnected WebSocket reuse & global callTimeout killing Live** | `preparedLive` had no TTL or liveness tracking; `AppModule` applied `callTimeout(90s)` globally on `OkHttpClient`; aborted sockets used graceful `close(1000)` instead of `abort()` (`webSocket.cancel()`). | `MAX_PREPARED_AGE_MS = 20_000L`, `isAlive` + eviction callback on `onFailure`/`onClosed`, `callTimeout(0)` on shared `OkHttpClient` (explicit per-call HTTP timeouts), immediate `abort()` on cancel/timeout, and 60s Live failure cooldown (`liveCooldownUntilMs`). |
| **6** | **Truncated sentences ("yarımçıq / pis nəticə")** | `GeminiLiveConnection` returned `250ms` after the first post-stop `inputTranscription` chunk (chopping trailing words on mobile RTT or SMART mode) AND returned pre-stop `committedTranscript` on timeout instead of falling back to full-audio Batch! | `300ms` settle only when `finished=true`, `900ms` settle otherwise; NEVER return pre-stop partial text on timeout—throw so full-audio Batch runs. |
| **7** | **Batch fallback failing with no model safety net** | v2 used `POST /v1beta/interactions` with custom payload and **zero** generative Flash fallbacks. `TranscriptExtractor.fromGenerateContent` also ignored `parts[].audioTranscription.text`. | 3-tier pipeline matching proven desktop `voicetyping-main`: Tier 1 Live (`gemini-3.5-transcribe-live` with bounded 200-chunk queue + `mime_type` wire schema) → Tier 2 `POST /v1beta/models/gemini-3.5-transcribe:generateContent` (`audioTranscriptionConfig`) → Tier 3 `gemini-2.5-flash` → `gemini-flash-latest` (`thinkingBudget = 0` on 2.5-flash). |
| **8** | **False "No speech detected" errors & clipped final syllable** | `PcmAudioValidator` used whole-recording `rms >= 35.0 && peak >= 240`, rejecting quiet speech or short words with pauses; immediate `recorder.stop()` clipped the last syllable. | Sliding 100ms window RMS (`maxWindowRms >= 22.0 && peak >= 96`) + `120ms` tail drain on normal user Stop (0ms on Cancel). |
| **9** | **Code-switching loss, lost audio on network blip, weak UX** | Default `["az-AZ"]` excluded `"en-US"`; network failures threw away long recordings; no live preview, waveform, timer, undo, backspace, enter, or key verification; Main-thread SharedPrefs I/O; unsafe `view.context as Activity` cast in `Theme.kt`. | Optional `codeSwitchingEnglish` (`["az-AZ", "en-US"]`), volatile in-RAM last-recording Retry buffer, live interim preview, 12-bar `WaveformView` + `MM:SS` timer, Undo/Backspace/Enter controls, Setup "Verify Key" + Quick Dictation Test Box, safe `findActivity()`, async `MainViewModel.refresh()`. |

---

## 3. Target v3.0.0 Architecture

```text
MainActivity (Compose Setup + Verify Key + Code-Switching/Preview/AutoReturn + Test Box)
   └─ MainViewModel ──> SecureApiKeyStore / TranscriptionSettingsRepository / TranscriptionRepository.verifyApiKey()

VoiceInputMethodService (Thin Android InputMethodService host)
   └─ VoiceImeView + WaveformView (Adaptive Dark/Light, Chips, Preview, Timer, Speak/Stop/Cancel/Retry/Undo/⌫/↵)
   └─ VoiceImeController (Pure Kotlin StateFlow State Machine, Generation Guards, Watchdog, In-RAM Retry, Formatting)
         ├── AudioCaptureSource / PcmAudioSource (Mutex-guarded AudioRecord, AudioFocus, NS/AGC, 120ms tail drain, 50ms chunks + level)
         └── TranscriptionRepository / GeminiTranscriptionRepository
               ├── Tier 1: GeminiLiveConnection (WSS BidiGenerateContent, 20s TTL preconnect, 200-chunk bounded queue, 60s cooldown)
               ├── Tier 2: gemini-3.5-transcribe:generateContent (audioTranscriptionConfig, adaptive 20s..60s timeout)
               └── Tier 3: gemini-2.5-flash -> gemini-flash-latest:generateContent (prompted fallback)
```

### Non-Negotiable Security & Privacy Invariants
- **Permissions:** Strictly `INTERNET`, `RECORD_AUDIO`, and opt-in audio/Bluetooth routing (`MODIFY_AUDIO_SETTINGS`, `BLUETOOTH` maxSdk=30, `BLUETOOTH_CONNECT`) in `AndroidManifest.xml`. No overlay, no Accessibility, no foreground service, no clipboard access.
- **Zero Editor Inspection:** Never call `getTextBeforeCursor`, `getTextAfterCursor`, or `getExtractedText`.
- **Password Field Protection:** `EditorSecurity.isPasswordInput` blocks recording, text insertion, and Live preconnect.
- **No Disk Audio/Transcript Persistence:** In-RAM retry PCM buffer (`lastFailedPcm`) lives strictly in volatile memory and is wiped on commit, new recording, editor change, IME hide, password field, and `onDestroy`.
- **Key Hygiene:** API key encrypted via Android Keystore AES-GCM, transmitted only in `x-goog-api-key` header, never in URLs, logs, git, or APK.

---

## 4. Priorities & Implementation Checklist

- **P0 — Docs, Branch, Domain, Settings & Audio Capture**
  - [x] Create `rewrite/v3-core` branch and initialize `PROJECT_STATE.md` & `HARNESS.md`
  - [x] Upgrade `TranscriptionConfig`, `TranscriptionRepository`, `SharedPreferencesTranscriptionSettingsRepository`
  - [x] Rewrite `PcmAudioValidator` (100ms sliding window RMS + perceptual level)
  - [x] Rewrite `PcmAudioSource` behind `AudioCaptureSource` / `AudioCaptureHandle` with `Mutex`, `AudioFocus`, `NoiseSuppressor`/`AutomaticGainControl`, and non-blocking tail drain / cancel
- **P1 — 3-Tier Gemini Transcription Engine**
  - [x] Update `AppModule` (`callTimeout = 0`, `ElapsedClock`, `AudioCaptureSource` binding)
  - [x] Rewrite `LiveMessageParser` (camelCase/snake_case, `interimInputTranscription`, `finished`, structured errors)
  - [x] Rewrite `GeminiLiveConnection` (`mime_type`, SMART/vocabulary guard, 300ms/900ms settle, never return pre-stop partial on timeout, `isAlive` + `abort()`)
  - [x] Update `TranscriptExtractor` (`audioTranscription` / `audio_transcription` + fallback text + quote stripping)
  - [x] Rewrite `GeminiTranscriptionRepository` (cancellable OkHttp `awaitResponse`, 20s TTL preconnect, 60s cooldown, bounded 200-chunk Live queue, 3-tier fallback, `transcribePcm`, `verifyApiKey`)
- **P2 — IME State Machine & Modern Keyboard UI**
  - [x] Create `VoiceImeUiState` and `VoiceImeController` (100% JVM-testable)
  - [x] Create `WaveformView` (12-bar animated visualizer with safe animator lifecycle)
  - [x] Rewrite `VoiceImeView` (WindowInsets safe, chips, live preview, timer, waveform, Speak/Stop/Cancel/Retry/Undo/⌫/↵)
  - [x] Refactor `VoiceInputMethodService` as thin lifecycle host
- **P3 — Setup Screen, ViewModel, Theme & Localization**
  - [x] Fix `Theme.kt` `findActivity()` cast safety
  - [x] Upgrade `MainUiState` & `MainViewModel` (async `refresh()`, `verifyApiKey()`, live settings updates)
  - [x] Upgrade `MainActivity` (Verify Key, Code-switching toggle, Auto-return & Preview toggles, 1-tap tech vocabulary helper, Quick Dictation Test Box)
  - [x] Update `values/strings.xml` and `values-az/strings.xml` with 100% key parity
  - [x] Bump `app/build.gradle.kts` to `versionCode = 9`, `versionName = "3.0.0"`
- **P4 — Verification, Emulator & APK Packaging**
  - [x] Full JVM unit tests (`TranscriptionConfigTest`, `PcmAudioValidatorTest`, `LiveMessageParserTest`, `GeminiLiveConnectionTest`, `TranscriptExtractorTest`, `GeminiTranscriptionRepositoryTest`, `VoiceImeControllerTest`) — **44 passed, 0 failed**
  - [x] Instrumented Android tests (`SharedPreferencesTranscriptionSettingsRepositoryTest`, `VoiceTypingScreenTest`) — **6 passed, 0 failed** on Android 14 AVD
  - [x] Run `./gradlew testDebugUnitTest lintDebug assembleDebug` (JDK 21) — **BUILD SUCCESSFUL, 0 lint errors**
  - [x] Run Android 14 emulator verification (`connectedDebugAndroidTest` + launch/IME smoke) — **passed, zero AndroidRuntime fatal errors**
  - [x] Build & audit `dist/VoiceTyping-Android-v3.0.0.apk` (permissions check, secret scan, SHA-256)
  - [x] Finalize `PROJECT_STATE.md`, `PLAN.md`, and clean commit on `rewrite/v3-core`

---

## 5. Verification Summary & Remaining Real-Phone QA

- **Artifacts:**
  - Release (signed, R8-minified, `1.4M`): `dist/VoiceTyping-Android-v3.1.1-release.apk` (`versionCode = 16`, `versionName = "3.1.1"`, SHA-256 `a6369f11a97f10b2fc5c812158803bf47ac136a8bcafb8c6a89b88c640964866`)
  - Debug (`11M`): `dist/VoiceTyping-Android-v3.1.1-debug.apk` (`versionCode = 16`, `versionName = "3.1.1-debug"`, SHA-256 `d4ab03a63edcb117c33f75644d82e3163b6473abf127709c0f3d76814e778da0`)
- **APK Security Audit:** `aapt2 dump permissions` confirms only `INTERNET`, `RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`, `BLUETOOTH` (`maxSdkVersion=30`), `BLUETOOTH_CONNECT`, and `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`; `aapt2 dump badging` confirms `provides-component:'ime'` and non-debuggable Release manifest; `apksigner verify` confirms APK Signature Scheme v2; zero embedded `AIza...` keys or editor inspection calls.
- **Automated Checks:** `74/74` JVM unit tests passed; `11/11` Android 14 emulator tests passed (`SharedPreferencesTranscriptionSettingsRepositoryTest` + `SharedPreferencesUsageStatsRepositoryTest` + `VoiceTypingScreenTest` + `VoiceImeViewLayoutTest`); `lintDebug`, `lintVitalRelease`, `assembleDebug`, and `assembleRelease` succeeded cleanly; Release R8 `MainActivity` cold launch clean (`TotalTime: 276`) with zero `AndroidRuntime` fatal errors.
- **v3.1.1 Top-Bar Switch-Back Fix & Direct Gboard Switching:**
  - **Root cause fixed:** `VoiceImeView.createChipButton` previously only set `minWidth = dp(44)` without resetting `minimumWidth = 0`, allowing Android's default `88dp` `Button` minimum width to inflate `AZ·EN`, `Smart`, `● Stay`, and `⚙` across the entire top bar and push `switchBackButton` (`⌨ Back` / `⌨ Geri`) off the right edge of 360dp phones.
  - Reset `minimumWidth` across `VoiceImeView` buttons (`createChipButton` uses `minimumWidth = 0` / `minWidth = 0` with `8dp` horizontal padding), pinned `settingsButton` (`44dp`) and `switchBackButton` (`>= 48dp`) on the right outside the weighted `leftChipGroup` so they never clip even at `320dp`.
  - Upgraded `VoiceInputMethodService.switchBack()` via `performImeSwitchFallback` (`switchToPreviousInputMethod` -> `switchToNextInputMethod(false)` -> `showInputMethodPicker`), added long-press on `⌨ Back`/`⌨ Geri` for the system keyboard picker, and added long-press on bottom `,` (with disabled guard during active recording/processing) for 1-handed direct switch back to Gboard.
- **v3.1.0 Polish, Paid-Tier Usage Tracker, Opt-In BT Mic & Signed Release:**
  - Set `keepScreenOn = true` during `STARTING_MIC` / `RECORDING` / `PROCESSING` in `VoiceImeView` (cleared on exit/detach) so long dictations never hit Android screen timeout.
  - Added `RippleDrawable` tactile feedback on all interactive IME buttons and Android 12+ (`API 31+`) Material You dynamic colors in both `VoiceImeView` and `Theme.kt` (curated fallback on API 26–30).
  - Added local monthly Paid-Tier usage/cost counter (`MonthlyUsageStats`, `UsageStatsRepository`, `SharedPreferencesUsageStatsRepository`, `MainActivity` card + reset button) tracking only duration & count per `"YYYY-MM"` with auto-rollover and zero stored audio/text.
  - Added opt-in Bluetooth headset microphone routing (`preferBluetoothMic = false` default, API 31+ `BLUETOOTH_CONNECT` runtime check + `setCommunicationDevice`, API 26–30 SCO fallback, guaranteed cleanup in `finally` before `abandonAudioFocus`).
  - Configured local gitignored release signing (`keystore.properties`) and OkHttp R8 rules for signed `assembleRelease`.
- **v3.0.5 Gboard-Comfort Keyboard UX:**
  - Removed distracting live-preview placeholder messages (`"words will appear here..."`) and kept silent 2-line height reserve until real interim text arrives, avoiding visual noise and layout jump.
  - Added Gboard-style 3-stage `⌫` backspace (`KEYCODE_DEL` tap, accelerating repeat from `350ms`, then `LONG_PRESS_ACTION` haptic + `selectAll`/`KEYCODE_DEL` clear-all at `>= 1600ms` with chunk `deleteBackward(8)` fallback) without reading editor contents.
  - Added bottom quick-edit row (`,` `.` `[ ‹ Space › ]` `?` `!`) with horizontal spacebar swipe cursor trackpad (`KEYCODE_DPAD_LEFT`/`RIGHT` + `CURSOR_TICK` haptic).
  - Added dual-mode Hold-to-Speak (`>= 400ms` release stops automatically, including `pendingStopAfterMicStart` during `STARTING_MIC`) alongside Tap-to-Speak.
  - Added dynamic smart `enterButton` icon/accent matching `EditorInfo.imeOptions` (`➤`/`⌕`/`✓`/`→`/`⇥`/`↵`).
- **v3.0.4 "Qızıl Orta" Keyboard UX (Stay/Auto-Return Chip & Opt-In Auto-Listen):**
  - Changed fresh-install default `autoReturnToPreviousKeyboard = false` (Stay open by default) while preserving existing saved preferences.
  - Added a live 1-tap `● Stay` / `↩ Auto` (`● Qal` / `↩ Avto`) chip on the `VoiceImeView` top bar (tappable even mid-recording/processing, persists without breaking recording or Live preconnect, and cancels pending post-commit switch-back if toggled off). Compacted top bar (`⚙` settings icon, short mode labels, tighter chip padding) for 360dp screens.
  - Added opt-in `autoStartOnOpen` (`false` default) in `TranscriptionConfig`, `SharedPreferencesTranscriptionSettingsRepository`, `MainActivity`, and `VoiceImeController`, automatically starting recording on fresh non-restarting keyboard open with guards for password fields, missing mic permission, missing API key, immediate hide, and manual tap races.
- **v3.0.2 Real-Time Live Streaming Deadlock Fix & Unified Manual VAD:**
  - **Root cause found:** Both `PcmAudioSource` (`flowOn(ioDispatcher)`) and `GeminiTranscriptionRepository.transcribe()` (`withContext(ioDispatcher)`) shared `Dispatchers.IO`, while `transcribeInScope` launched `collectorJob` with `CoroutineStart.UNDISPATCHED`. Kotlin's `flowOn` same-context fast path ran blocking `AudioRecord.read(..., READ_BLOCKING)` inline on the parent coroutine until Stop, stalling `acquirePrepared()` / `connect()` / `sendAudio()` / `onLiveStatusChanged(true)` / live preview on `"Connecting Live stream..."` and forcing Batch fallback for longer recordings.
  - **Fix applied:** Changed `collectorJob` to default `launch {}` (`CoroutineStart.DEFAULT`), upgraded `liveQueueOverflowed` to `AtomicBoolean`, confined `VoiceImeController.lastLevelDispatchMs` locally inside `startRecording()`, unified Manual VAD (`automatic_activity_detection.disabled = true`) across `showLivePreview = false/true` with cumulative interim prefix deduplication, enforced a single total connect deadline (`4_000ms`), preserved WebSocket close codes/reasons in `lastError`, and added sanitized debug-only `VoiceTypingLive` logs.
- **v3.0.3 Live Preview 2-Line Tail Fix:**
  - **Root cause found:** Android `TextView` ignores `ellipsize = TextUtils.TruncateAt.START` when `maxLines > 1`, so `maxLines = 3` clipped lines 4+ downward while speech continued streaming and transcribing normally.
  - **Fix applied:** Added pure Kotlin `LivePreviewTailFitter` + `StaticLayout.Builder` measurement inside `VoiceImeView` (`minLines = 2`, `maxLines = 2`, no `ellipsize`), automatically scrolling older words out cleanly behind `"… "` and caching `(lastPreviewRawText, lastPreviewAvailWidth)` + `OnLayoutChangeListener` updates.
- **Remaining Manual Real-Device QA:** See Section 4 of [HARNESS.md](HARNESS.md) for testing live microphone capture, real Gemini API key verification, `Listening · Live` + real-time 2-line tail preview on long speech, AZ+EN code-switching accuracy, offline RAM retry, and Birbank compatibility on a physical phone.

---

## 6. Session Continuation Protocol

### Merge Preparation Checkpoint (2026-12-07)

- Current branch: `rewrite/v3-core` at `5d7285f` (`3.1.1`, version code 16). Its working tree was clean before this checkpoint.
- Fetched current `origin/main` at `5a2f3fa` (`Show Android keyboard screenshot in README`). It is one README-only commit beyond the recorded `c31ee70` base; `rewrite/v3-core` is 9 commits ahead and 1 behind.
- `git merge-tree --write-tree origin/main HEAD` completed without conflicts. Merge result tree: `b337230160e5c076f33df8c9bd9e7a34de389ec7`.
- `env JAVA_HOME=/home/fadayat/.jdks/jdk-21 ./gradlew testDebugUnitTest lintDebug assembleDebug` passed. Existing XML reports show 74 JVM tests, 0 failures, and 0 skipped. Lint has 0 errors and 18 warnings. Debug assembly passed.
- `env JAVA_HOME=/home/fadayat/.jdks/jdk-21 ./gradlew lintVitalRelease assembleRelease` passed. `app/build/outputs/apk/release/app-release.apk` reports version code 16/name 3.1.1, verifies with APK Signature Scheme v2, declares the internet, microphone, audio-routing, and Bluetooth permissions, and provides the IME component. No embedded `AIza...` key was found.
- Rebuilt release APK SHA-256: `2bf134b11b2463928b2a478cdeadd51d62f3e0725bc7ee8c1817ec6f670a493f`. The earlier `dist/` release APK hash recorded above (`a6369f...`) belongs to a prior local artifact.
- `git diff --check origin/main...HEAD` passed. No tracked signing files or API-key pattern matches were found. Existing `keystore.properties` and `dist/` are gitignored.
- GitHub lists no PR from `rewrite/v3-core` and no CI run for that branch. Its latest public Android release remains `v2.0.2`; the `v3.1.1` APKs in `dist/` are local evaluation artifacts, not official downloads.

### Candidate verification after review (2026-12-08)

- Tied Undo to the last dictation's editor-confirmed range. Moving the caret or selecting text clears Undo. A late audio callback from an old field can no longer supply the recording for a later session's retry.
- Added four JVM regression tests for caret movement, selection/composition, missing or stale acknowledgments and late audio callbacks. All 78 JVM tests and 11 instrumentation tests passed. Instrumentation used a fresh Android 14 virtual device and mocked Gemini responses.
- Debug assembly, debug lint and release lint passed. Debug lint reported 18 warnings and zero errors. The proposed merge with `origin/main` at `5a2f3fa` includes the upstream README screenshot. A clean checkout of the combined tree built a minified unsigned release APK with version 3.1.1 (code 16) and its IME component, without local signing files.
- Public v2.0.2 beta and the signed v3 release have different application IDs and separate credentials. The local signed APK hashes above describe builds from before these two fixes. A signed candidate from the reviewed source still needs physical-device checks for dictation, Bluetooth routing, editor insertion and keyboard switching. Remote PR CI and public release remain pending.

If resuming later:
1. Check `git status` and read this file (`PROJECT_STATE.md`) + [HARNESS.md](HARNESS.md).
2. Always export JDK 21 before running Gradle (`export JAVA_HOME=.../jdk-21`; JDK 25 is incompatible with AGP 8.7.2).
3. Keep `PLAN.md` and `dist/` untracked (`.gitignore` excludes them); never add personal home paths or API keys to any file.
4. Update Section 4 and Section 7 when completing new milestones.

---

## 7. Execution Log

- **2026-11-28 (P0 started):** Created branch `rewrite/v3-core` from `multilingual-v2.1` (`8760999`). Inspected desktop `voicetyping-main` (`google-genai` 2.34.0 wire schemas) and audited all Android source files. Initialized `PROJECT_STATE.md` and `HARNESS.md`.
- **2026-11-28 (P0–P4 completed):** Rewrote `TranscriptionConfig`, `TranscriptionRepository`, `SharedPreferencesTranscriptionSettingsRepository`, `PcmAudioValidator`, `PcmAudioSource`, `LiveMessageParser`, `GeminiLiveConnection`, `TranscriptExtractor`, `GeminiTranscriptionRepository`, `AppModule`, `VoiceImeController`, `WaveformView`, `VoiceImeView`, `VoiceInputMethodService`, `Theme`, `MainViewModel`, `MainActivity`, and EN/AZ string resources. Verified `44/44` JVM tests, `lintDebug`, `assembleDebug`, `6/6` Android 14 emulator tests, and `dist/VoiceTyping-Android-v3.0.0.apk` audit.
- **2026-11-28 (v3.0.1 opt-in Auto-VAD live preview):** Kept Manual VAD (`disabled = true`) as the default (`showLivePreview = false`, `live_streaming_preview` key) for top quality, and wired opt-in Auto-VAD (`disabled = false`, `silence_duration_ms = 600`, `audioStreamEnd`) plus `Live`/`Batch` route status indicator and stable preview strip. Verified `47/47` JVM unit tests, `lintDebug`, `assembleDebug`, `6/6` Android 14 emulator tests, and `dist/VoiceTyping-Android-v3.0.1.apk` (`versionCode = 10`).
- **2026-11-28 (v3.0.2 real-time Live concurrency fix):** Fixed `CoroutineStart.UNDISPATCHED` + `flowOn(Dispatchers.IO)` thread-hijack deadlock blocking Live WebSocket connect/streaming until Stop, switched `liveQueueOverflowed` to `AtomicBoolean`, localized `VoiceImeController.lastLevelDispatchMs`, unified Manual VAD (`disabled = true`) with cumulative interim deduplication, enforced a single 4s connect deadline, preserved WS close codes/reasons, and added sanitized `VoiceTypingLive` debug logging. Verified `48/48` JVM unit tests, `lintDebug`, `assembleDebug`, `6/6` Android 14 emulator tests, and `dist/VoiceTyping-Android-v3.0.2.apk` (`versionCode = 11`).
- **2026-11-28 (v3.0.3 2-line live preview tail fix):** Added `LivePreviewTailFitter` + `StaticLayout.Builder` exact line-start measurement inside `VoiceImeView` (`minLines = 2`, `maxLines = 2`, `ellipsize = null`, layout cache + width-change listener) so long dictations keep the newest 2 lines visible behind `"… "`. Verified `55/55` JVM unit tests, `lintDebug`, `assembleDebug`, `6/6` Android 14 emulator tests, and `dist/VoiceTyping-Android-v3.0.3.apk` (`versionCode = 12`).
- **2026-12-01 (v3.0.4 "Qızıl Orta" UX upgrade):** Set fresh-install default `autoReturnToPreviousKeyboard = false` (Stay open), added live `● Stay` / `↩ Auto` (`● Qal` / `↩ Avto`) chip on the compact 360dp-safe IME top bar, and added opt-in `autoStartOnOpen` setting to start listening automatically on fresh keyboard open with strict safety guards. Verified `61/61` JVM unit tests, `lintDebug`, `assembleDebug`, `6/6` Android 14 emulator tests, APK security audit, and `dist/VoiceTyping-Android-v3.0.4.apk` (`versionCode = 13`).
- **2026-12-02 (v3.0.5 Gboard-comfort UX upgrade):** Removed live-preview placeholder text, added 3-stage `⌫` backspace (tap, accelerating repeat, `>= 1.6s` selectAll+DEL clear-all with chunk fallback), added bottom quick punctuation + spacebar cursor trackpad row, added Hold-to-Speak (`>= 400ms`) alongside Tap-to-Speak, and added dynamic `EditorInfo` smart action key (`➤`/`⌕`/`✓`/`→`/`⇥`/`↵`). Verified `68/68` JVM unit tests, `lintDebug`, `assembleDebug`, `6/6` Android 14 emulator tests, APK security audit, and `dist/VoiceTyping-Android-v3.0.5.apk` (`versionCode = 14`).
- **2026-12-02 (v3.1.0 polish, usage counter, opt-in BT mic & signed Release):** Added `keepScreenOn` during active capture/processing, `RippleDrawable` + API 31+ Material You dynamic colors across IME and Compose theme, local monthly Paid-Tier usage/cost counter (`UsageStatsRepository` + `MainActivity` card/reset), opt-in Bluetooth headset mic routing (`PcmAudioSource` + runtime `BLUETOOTH_CONNECT`), and signed R8-minified `assembleRelease` (`versionCode = 15`). Verified `71/71` JVM unit tests, `lintDebug`, `lintVitalRelease`, `7/7` Android 14 emulator tests, Release R8 emulator smoke launch (`TotalTime: 231`), `apksigner` & `aapt2` audits, and packaged `dist/VoiceTyping-Android-v3.1.0-release.apk` + `dist/VoiceTyping-Android-v3.1.0-debug.apk`.
- **2026-12-02 (v3.1.1 top-bar switch-back fix & direct Gboard switch):** Fixed hidden top-bar `⌨ Back` / `⌨ Geri` clipping caused by Android's default `88dp` `Button.minimumWidth`, pinned `⚙` (`44dp`) + `⌨` (`>= 48dp`) cleanly on the right across `320dp`/`360dp` EN/AZ layouts, upgraded `switchBack()` fallback (`previous` -> `next` -> `picker`), added long-press keyboard picker on `⌨`, and added 1-handed `,` long-press switch back. Verified `74/74` JVM unit tests (`VoiceImeSwitchFallbackTest`), `11/11` Android 14 emulator tests (`VoiceImeViewLayoutTest`), `lintDebug`, `lintVitalRelease`, Release R8 emulator cold launch (`TotalTime: 276`), `apksigner` & `aapt2` audits, and packaged `dist/VoiceTyping-Android-v3.1.1-release.apk` + `dist/VoiceTyping-Android-v3.1.1-debug.apk`.

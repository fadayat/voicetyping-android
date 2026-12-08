# VoiceTyping Android — Verification & QA Harness

Use this harness to verify build integrity, concurrency/protocol unit tests, UI tests, security invariants, and real-device behavior.

> **JDK Note:** AGP 8.7.2 / Kotlin 2.0.21 requires **JDK 17 or JDK 21** (JDK 25 fails with `IllegalArgumentException`). Export `JAVA_HOME` and `ANDROID_HOME` appropriately for your workstation before running Gradle or SDK tools.

```bash
export JAVA_HOME="${JAVA_HOME:-/path/to/jdk-21}"
export ANDROID_HOME="${ANDROID_HOME:-/path/to/android-sdk}"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"
```

---

## 1. Offline Automated Verification (No API Key / No Emulator Required)

Runs all JVM unit tests (audio validation, Live WebSocket protocol via `MockWebServer`, 3-tier fallback & cancellation, `VoiceImeController` state machine), Android Lint, and Debug APK assembly:

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Expected:
- All unit tests pass (`0 failed`, `0 skipped`).
- `lintDebug` completes with `0` errors.
- `app/build/outputs/apk/debug/app-debug.apk` is generated.

---

## 2. Instrumented Emulator Tests (Android 14 AVD)

If running the local Android 14 emulator (`voicetyping_api34_test`), note that headless SwiftShader can trigger native `SIGSEGV` in Emulator 37.2.12. Boot with host GPU and Vulkan disabled:

```bash
emulator -avd voicetyping_api34_test -no-audio -no-boot-anim -no-snapshot -gpu host -feature -Vulkan &
adb wait-for-device
# Wait until boot finishes:
adb shell getprop sys.boot_completed

# Ensure Gboard (not VoiceTyping) is default IME before Hilt Compose tests:
adb shell ime set com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME || true

./gradlew connectedDebugAndroidTest
```

Smoke check the installed app and IME service:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell ime list -a | grep -A3 az.fadayat.voicetyping
adb shell am start -n az.fadayat.voicetyping.debug/az.fadayat.voicetyping.MainActivity
adb logcat -d -s AndroidRuntime:E ActivityManager:E
```

After verification, restore Gboard as default IME if changed and shut down the emulator cleanly:

```bash
adb emu kill
```

---

## 3. Security, Privacy & Artifact Audit

Run these checks before packaging or committing:

```bash
# 1. Check INTERNET, RECORD_AUDIO, MODIFY_AUDIO_SETTINGS, BLUETOOTH (through API 30),
# BLUETOOTH_CONNECT and the app-private AndroidX dynamic receiver permission.
aapt2 dump permissions app/build/outputs/apk/debug/app-debug.apk

# 2. Verify IME service declaration (and absence of Accessibility/Overlay services)
aapt2 dump badging app/build/outputs/apk/debug/app-debug.apk | grep -E "provides-component|uses-permission|package:"

# 3. Verify zero embedded Google API keys in APK or tracked files
strings app/build/outputs/apk/debug/app-debug.apk | grep -E "AIza[0-9A-Za-z_-]{20,}" || echo "OK: No embedded keys in APK"
git grep -nE "AIza[0-9A-Za-z_-]{20,}|/home/[a-zA-Z0-9._-]+|/Users/[a-zA-Z0-9._-]+" || echo "OK: Repo clean"

# 4. Verify git whitespace and cleanliness
git diff --check
```

Package local distribution APK (gitignored under `dist/`):

```bash
mkdir -p dist
cp app/build/outputs/apk/debug/app-debug.apk dist/VoiceTyping-Android-v3.1.1-debug.apk
sha256sum dist/VoiceTyping-Android-v3.1.1-debug.apk
```

Optional personal Telegram delivery (only when the user explicitly requests delivery in the active session):

```bash
hermes send --to telegram "VoiceTyping Android v3.1.1 (debug) ready
MEDIA:$PWD/dist/VoiceTyping-Android-v3.1.1-debug.apk"
```

---

## 4. Real-Device Manual QA Checklist (User Microphone & Live Gemini Key)

Automated tests mock Gemini HTTP/WebSocket traffic and audio hardware. On a physical Android phone, check the exact v3.1.1 candidate chosen for distribution.

1. **Installation and key.** Check in-place beta upgrades with the same debug package name and signer. Check the signed release separately alongside the public v2.0.2 beta. It has its own application ID, so enable its keyboard, grant microphone permission and enter the key again.
2. **Test Box Dictation:** Enable/select VoiceTyping IME → open in-app **Quick Dictation Test** field → tap **Speak / Danış**, say a natural Azerbaijani sentence mixed with English tech terms (e.g. *"Bu gün backend API-də kiçik bug düzəltdik"*), tap **Stop / Dayandır**.
   - Expected: Animated waveform + timer respond to voice; live preview appears if enabled; full transcript is committed cleanly with zero trailing word truncation.
3. **Cancel & No-Freeze Check:** Start recording and immediately tap **Cancel** during `STARTING_MIC`, during `RECORDING`, and during `PROCESSING` (or with airplane mode / slow network).
   - Expected: Instant return to `IDLE`, zero stuck UI, zero partial text inserted.
4. **Offline Retry Check:** Turn off internet, dictate a sentence, stop → confirm error message appears with **Retry last audio** button → turn internet back on → tap **Retry** → confirm saved RAM audio transcribes and commits cleanly; confirm switching fields clears the buffer.
5. **Quiet speech and consecutive dictation.** Disable auto-return and dictate two sentences. Check the separating space and undo the second sentence while the cursor remains at its end. Dictate again, tap elsewhere in the same field and confirm Undo becomes unavailable. Check backspace, Enter and quiet speech.
6. **Password Field & Banking Sanity:** Focus a password field (e.g., API key input or system login) → verify VoiceTyping shows the password-blocked banner and disables recording. Open sensitive apps (e.g., Birbank) and confirm normal behavior and that Gboard remains installed/intact.

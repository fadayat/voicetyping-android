# Privacy

Updated 8 December 2026 for the v3.1.1 candidate.

VoiceTyping is a client-side Android application. It has no separate application backend, user accounts, advertising, or analytics SDKs.

## Data handled by the app

- **Microphone audio.** Tapping the voice button starts capture. Enabling the optional auto-start setting also allows capture when the keyboard opens in an eligible field with microphone permission. Auto-start is off by default. Audio goes to Google's Gemini API for transcription.
- **Transcript:** Received from Gemini and inserted into the active editor through Android's standard `InputConnection` API.
- **Gemini API key:** Supplied by the user and encrypted with AES-GCM using a non-exportable Android Keystore key.
- **Transcription preferences:** The selected language, transcription mode, and optional personal vocabulary are stored in app-private preferences on the device. Personal vocabulary is sent with each transcription request when it is not empty.
- **Permissions.** The keyboard uses the microphone, internet and audio-routing permissions. Optional headset routing uses Bluetooth access, including Nearby Devices permission on Android 12 and later.
- **Local usage estimate.** The app stores monthly dictation counts and audio durations by transcription route in private preferences to estimate usage. You can reset the counter in settings.

VoiceTyping does not request Accessibility, display-over-other-apps, notification-listener, contacts, storage, or clipboard access. It does not read the current editor contents. Recording and transcript insertion are blocked in password fields.

When the keyboard appears in a normal text field, the app may prepare an authenticated Gemini Live connection. Audio starts streaming once capture begins. Debug builds may log connection and response times.

## Storage and retention

- The app does not write microphone audio or transcript history to files or a database.
- Audio stays in memory for the active recording, validation and batch fallback. After a failure, the last recording can be retried in the same field. Switching fields, hiding the keyboard, starting another recording or successfully inserting the text clears the retry buffer.
- The encrypted API key remains on the device until the user clears it or uninstalls the app.
- Transcription preferences remain on the device until the user changes them, clears app data, or uninstalls the app.

## Network services

Audio, the API key, enabled personal vocabulary, and request metadata are transmitted directly from the device to Google's Gemini API over TLS. Google's terms and privacy practices apply. Users should not dictate or add vocabulary they are not authorized to send to the service.

## Input-method access

Android gives the active keyboard an `InputConnection` for the focused editor. VoiceTyping uses it to insert transcripts and carry out user-selected keyboard actions such as backspace and cursor movement. Android reports selection offsets. The app does not request existing text from the editor. Fields marked as passwords block dictation.

## Backups

Android backup is disabled. Data-extraction rules also exclude application data from cloud backup and device transfer.

## User controls

The user can stop recording, switch back to another keyboard, revoke microphone permission, disable the input method, clear the API key, or uninstall the app.

## Public project notice

This document describes the open-source code in this repository. Modified builds may behave differently. Review source and build provenance before installing third-party APKs.

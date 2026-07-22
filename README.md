# Vokta

**A private, self-hosted, open-source AI voice recorder — an alternative to Plaud / HiDock.**

Vokta turns a cheap BLE "AI recorder" card device (the Actions ATS2837 / "AIDVRLink /
DVR Link / LA518" family sold on AliExpress) into a fully self-hosted call & meeting
recorder. It records calls/meetings over Bluetooth, syncs wirelessly to **your own server**, and
transcribes + diarizes + summarizes on **your own GPU** — no vendor cloud, no
subscription, no audio leaving your infrastructure.

> Built by reverse-engineering the device's undocumented BLE protocol from scratch. See
> [`reverse-engineering/PROTOCOL.md`](reverse-engineering/PROTOCOL.md).

## What it does

- 🔴 **Automatic call recording** — a background service keeps the pen awake and records
  every call (outgoing *and* incoming) with zero taps; stops and syncs on hang-up.
- 📡 **Wireless sync** over BLE — pull recordings off the pen, no cable.
- ✍️ **Transcription + speaker diarization** (Whisper large-v3 + pyannote) on your server.
- 🧠 **Summaries + action items** via your own LLM gateway.
- ▶️ **Playback**, per-recording **delete-from-memory**, on-device **Material 3** UI.
- ⬆️ **In-app OTA updates**.

## Architecture

```
 [BLE recorder pen] --Bluetooth GATT--> [Vokta Android app] --HTTPS--> [your server]
   Actions ATS2837                         Kotlin / Jetpack Compose            Whisper (GPU)
   records to flash                        holds connection, auto-records      pyannote diarization
                                           pulls MP3, uploads                   LLM summary
```

The Android app talks to a small bearer-token REST API (`/api/mobile/*`) on your server.
This repo is the **Android client**; the reference server here is [T7], but any backend
implementing the same endpoints works:

| Endpoint | Purpose |
|---|---|
| `GET /api/mobile/recordings` `?q=` | list recordings + transcripts (optional full-text search) |
| `GET /api/mobile/recordings/{id}` · `DELETE` | one recording (incl. segment timings) · remove from memory |
| `POST /api/mobile/recordings/{id}/summarize` | on-demand summary |
| `POST /api/mobile/recordings/{id}/ask` | grounded Q&A over the transcript |
| `POST /api/mobile/upload` | receive a pulled MP3 → transcribe pipeline |
| `GET /api/mobile/audio/{id}` | stream the MP3 for playback (supports HTTP Range/seek) |
| `GET /api/mobile/version` · `GET /api/mobile/apk` | OTA |

## The pen protocol (reverse-engineered)

Cleartext BLE GATT, no encryption. Control on `f0f1`/`f0f2`, file data on `f0f4`.
Commands are `80 08 02 <op> <len> <payload> 00 00` (a fixed `0000` trailer, **not** a
checksum). Key opcodes: `0x06` start recording · `0x07` stop+save · `0x0a` list ·
`0x0b` download · `0x0d` delete. Full map in
[`reverse-engineering/PROTOCOL.md`](reverse-engineering/PROTOCOL.md).

## Build

Requires Android SDK 34 + JDK 17.

```bash
./gradlew assembleDebug
# APK at app/build/outputs/apk/debug/app-debug.apk
```

On first launch, enter your server URL and mobile token, then enable
**Automatic call recording** in Settings.

## Status & roadmap

Working: BLE record/sync/delete, auto-record on call (with battery-optimization
exemption + system-managed auto-reconnect that survives Doze), a **live device
dashboard** (connection, battery %, last-sync, and a one-tap **manual meeting
record** button), **low-battery + call-summary notifications**, transcription,
diarization, summary, playback, **background OTA** (downloads via DownloadManager so
it survives leaving the app; auto-checks for new versions without a restart),
**synced tap-to-seek transcript playback**
(tap a line to jump there; the active line highlights as it plays), **per-recording
Ask-AI** (grounded Q&A over the transcript), **full-text search** across transcripts,
and **share/export** of the summary + timestamped transcript. Planned (see issues):
decode the device recording-mode byte, custom summary templates, persistent speaker
naming, word-level (WhisperX) highlighting, calendar-aware meeting titles.

## License

MIT — see [LICENSE](LICENSE). Not affiliated with Plaud Inc. or HiDock; "Plaud" and
"HiDock" are trademarks of their respective owners and are referenced only descriptively.

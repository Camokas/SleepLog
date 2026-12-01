# ~ $ sleeplog▌

A sleep diary for Android that looks like a terminal.
Log a night in a few seconds, then see charts, stability, debt and slumps.

**No background work. No ads, no analytics, no account.** · Android 8.0+ · ~1.6 MB

**[⬇ Download the latest APK](https://github.com/Camokas/SleepLog/releases/latest)**

> The interface is in **Russian**, with shell-style English commands.

> **Coming from 1.0.0?** 1.1.0 is signed with a new key and installs as a separate app.
> In the old app: `cfg → export`. In the new one: `cfg → import`. Check that your records are
> there, then uninstall the old app.

<p align="center">
  <img src="docs/screenshots/home.png" width="260" alt="Home screen: last night, diagnostics">
  <img src="docs/screenshots/add.png" width="260" alt="New record form with time wheels">
  <img src="docs/screenshots/plot.png" width="260" alt="Duration and sleep window charts">
  <img src="docs/screenshots/stat.png" width="260" alt="Stability score and summary">
  <img src="docs/screenshots/log.png" width="260" alt="History grouped by month">
</p>

<p align="center"><sub>home · new record · charts · analysis · history — rendered by the test suite from generated sample data</sub></p>

## Features

**Logging**
- Bedtime and wake-up time on spinning wheels, with a calendar for the days you forgot
- How rested you felt and how sleepy you were during the day, 0–10 (sleepiness can be added later)
- Optional note, automatic naps, overlap warnings, undo

**Insights**
- Last night in big block digits and short diagnostics in `[ok]` / `[warn]` / `[err!]` style
- Charts: duration, sleep window, well-being, calendar heatmap (7 days to all time)
- Stability score, sleep regularity index, sleep debt, social jetlag, streaks
- Slump periods, and how sleep length and bedtime relate to how you feel

**Sync and updates**
- Optional two-way sync through your own Dropbox, set up like Obsidian's Remotely Save,
  with optional password encryption
- A reminder when a newer release appears on GitHub, with the notes and a download link

**Comfort**
- Four accent colours, animations and haptics you can turn off
- Stays responsive with years of records

## Your data

- Stored in SQLite in the app's private storage. Every change is one fully synced transaction.
- Daily snapshots are kept for the last 14 days with changes, plus a safety copy before
  any import, restore or wipe.
- A damaged database is set aside, never deleted, and the log is rebuilt from a snapshot.
- Export to a readable JSON file (verified after writing) or to CSV.
  Import can **merge** with the current log or **replace** it.
- Android's own backup, if enabled on your phone, may copy the database to your Google account
  or move it to a new device. The system does that. Dropbox keys are never part of it.

Local snapshots disappear when the app is uninstalled, so keep an exported file or Dropbox
sync as a second copy.

## Network

The only permission is `INTERNET`, used while the app is open for two things:

| What | When | Sent |
|---|---|---|
| `api.github.com`, latest release | on opening, at most every 6 hours, or on demand; can be switched off | nothing about you |
| Dropbox, one file | only after you connect it: on opening, after changes, on demand | your sleep log, to your own account, encrypted if you set a password |

## Dropbox sync

Sync uses a Dropbox app that you own, so no third party sits in between. Once, in three minutes:

1. Open <https://www.dropbox.com/developers/apps> and press **Create app**.
2. Choose **Scoped access**, then **App folder**, and give it any name.
3. On **Permissions**, enable `files.content.read` and `files.content.write`, then **Submit**.
4. On **Settings**, copy the **App key**. The app secret is not needed.

In SleepLog: `cfg → подключить Dropbox`, paste the key, press **1**, allow access, paste the
code Dropbox shows, press **2**. The file is `Apps/<your app name>/sleeplog-sync.json`.

How it protects the log:

- Records are merged one by one: the later edit wins, deletions travel too, and the same night
  entered on two phones becomes one.
- The cloud file is only replaced if it is still the version just read. If another phone wrote
  in between, the sync starts over.
- If more than half of the records (and at least 5) would be overwritten or removed on either
  side, nothing happens until you choose which side is right.
- A snapshot is taken before a sync changes or removes anything on the phone.
- An unreadable or newer-format cloud file is never overwritten without asking.
- Closed means closed: there are no timers or background jobs.

Signing in uses OAuth 2 with PKCE; the keys are stored on the phone, encrypted with the
Android Keystore.

### Encryption

Optional, and off until you choose a password (when connecting, or later in `cfg`).

- The file is encrypted on the phone with **AES-256-GCM**. The key is derived from your password
  with **PBKDF2-HMAC-SHA256**, 600,000 iterations and a random salt. Only Android's own
  cryptography is used.
- The password is never stored. The phone keeps the derived key, protected by the Android
  Keystore. Enter the same password on your other devices.
- Tampering with any part of the file, header included, is detected.
- While encryption is on, the app never uploads a readable file: not when the key is lost, not
  when switching on failed halfway, and not over a readable file somebody else left there
  without asking you.
- **A forgotten password cannot be recovered.** The records on your phone are unaffected, and
  you can replace the cloud file from the phone.
- Not covered: the records on the phone, exports, CSV and local snapshots. Dropbox can still see
  that the file exists, its size and when it changes. Readable versions uploaded before you
  switched encryption on stay in Dropbox's version history.
- Every synchronised device needs version 1.2.0 or newer.

<details>
<summary>Save file format</summary>

```json
{
  "format": "sleeplog",
  "version": 1,
  "exportedAt": "2026-11-29T10:00:00",
  "settings": { "targetBed": "23:00", "targetWake": "07:00" },
  "goalUpdated": 0,
  "deleted": [{"id":"b2","at":1795975200000}],
  "count": 1,
  "entries": [
    {"id":"a1","date":"2026-11-29","bed":"23:40","wake":"07:15","rested":7,"sleepy":null,"note":"","created":0,"updated":0}
  ]
}
```

With encryption on, the Dropbox file is an envelope around this document instead:

```json
{"format":"sleeplog","version":2,"cipher":"AES-256-GCM","kdf":"PBKDF2-HMAC-SHA256",
 "iterations":600000,"salt":"…","nonce":"…","data":"…"}
```

The header fields `format|version|cipher|kdf|iterations|salt` joined with `|` are the
additional authenticated data; `data` is ciphertext followed by the 16-byte tag.

`date` is the day you woke up. `sleepy` and `rested` are `0..10` or `null`. `deleted` and
`goalUpdated` are used by sync and are optional. An unencrypted Dropbox file has the same
format, so it can also be imported by hand.

</details>

## How the numbers work

| Term | Meaning |
|---|---|
| Night / nap | The longest sleep of a day is the night, the rest add to the daily total |
| On goal | At most 30 minutes shorter than your desired sleep length |
| Sleep debt | Shortfall against the goal over 14 days; longer nights pay it back |
| Stability, 0–100 | Spread of bedtime (40%), wake-up (40%) and length (20%): ±15 min or less is 100, ±2 h or more is 0. Needs 3 nights |
| Regularity index | Minute-by-minute similarity of consecutive logged days |
| Slump | 2+ nights in a row that are an hour or more short, or rated 4/10 or lower |
| Social jetlag | Shift of mid-sleep on weekends compared with weekdays |

Times are stored as wall-clock times, so a night with a daylight-saving change can be off by an hour.

## Build

You need JDK 17 or newer and the Android SDK (platform 37.1, build-tools 37.0.0).
Point `ANDROID_HOME` at the SDK, then:

```bash
./gradlew assembleDebug
```

The APK appears in `app/build/outputs/apk/debug/`.

To build your Dropbox App key into the app, add `-Psleeplog.dropboxAppKey=<key>`.

```bash
./gradlew testDebugUnitTest                                   # tests
./gradlew testDebugUnitTest -Proborazzi.test.record=true      # tests + screenshots
```

<details>
<summary>Signed release builds</summary>

Create `keystore/keystore.properties` next to your key (the folder is ignored by git):

```properties
storeFile=your-key.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Then run `./gradlew assembleRelease`. Without this file the release APK is unsigned.

Android only updates an installed app in place if the new APK is signed with the same key.
An APK you sign yourself cannot be installed over the one from Releases: export your data first.

`build.ps1` is a helper for a Windows setup with all tools in a local `.toolchain/` folder.

</details>

## Under the hood

Kotlin and Jetpack Compose with a custom terminal-style UI kit (no Material), charts drawn on
`Canvas`, plain SQLite, no third-party runtime libraries beyond AndroidX and coroutines.

```
app/src/main/kotlin/dev/sleeplog/
  core/    model, statistics, merging (pure Kotlin)
  data/    database, save file, backups
  sync/    Dropbox sign-in, API client, sync engine, encryption
  update/  release check
  net/     HttpURLConnection wrapper
  ui/      screens, charts, terminal widgets
app/src/test/   logic, storage, sync and UI tests (JUnit, Robolectric, Roborazzi)
```

## License

[MIT](LICENSE). The bundled [JetBrains Mono](https://github.com/JetBrains/JetBrainsMono) font is
licensed under the [SIL Open Font License](licenses/JetBrainsMono-OFL.txt).

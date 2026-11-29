# ~ $ sleeplog▌

A sleep diary for Android that looks like a terminal.
Log a night in a few seconds, then see charts, stability, debt and slumps.

**No internet. No permissions. No background work.** · Android 8.0+ · ~1.6 MB

**[⬇ Download the latest APK](https://github.com/Camokas/SleepLog/releases/latest)**

> The interface is in **Russian**, with shell-style English commands.

| `home` | `add` | `plot` | `stat` | `log` |
|:---:|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/home.png" width="180" alt="Home screen: last night, diagnostics"> | <img src="docs/screenshots/add.png" width="180" alt="New record form with time wheels"> | <img src="docs/screenshots/plot.png" width="180" alt="Duration and sleep window charts"> | <img src="docs/screenshots/stat.png" width="180" alt="Stability score and summary"> | <img src="docs/screenshots/log.png" width="180" alt="History grouped by month"> |

<sub>Screenshots are rendered by the test suite from generated sample data.</sub>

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
  or move it to a new device. The system does that; the app itself has no network access.

Local snapshots disappear when the app is uninstalled, so keep an exported file somewhere safe.

<details>
<summary>Save file format</summary>

```json
{
  "format": "sleeplog",
  "version": 1,
  "exportedAt": "2026-11-29T10:00:00",
  "settings": { "targetBed": "23:00", "targetWake": "07:00" },
  "count": 1,
  "entries": [
    {"id":"a1","date":"2026-11-29","bed":"23:40","wake":"07:15","rested":7,"sleepy":null,"note":"","created":0,"updated":0}
  ]
}
```

`date` is the day you woke up. `sleepy` and `rested` are `0..10` or `null`.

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
  core/   model, statistics, analysis (pure Kotlin)
  data/   database, save file, backups
  ui/     screens, charts, terminal widgets
app/src/test/   logic, storage and UI tests (JUnit, Robolectric, Roborazzi)
```

## License

[MIT](LICENSE). The bundled [JetBrains Mono](https://github.com/JetBrains/JetBrainsMono) font is
licensed under the [SIL Open Font License](licenses/JetBrainsMono-OFL.txt).

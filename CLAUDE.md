# CLAUDE.md: AI handoff for `screwbot`

Android app `com.screwbot.app`: plays a screw puzzle (unscrew plates, spare holes, countdown) from screenshots, using
accessibility taps and a floating panel. User-facing strings are bilingual **Vietnamese / English**. Reply to the user in Vietnamese.

## Build & test

```bash
export JAVA_HOME="C:\Program Files\Android\openjdk\jdk-21.0.8"
./gradlew :core:test                                   # plays whole levels, ~1 min (classes run in parallel)
./gradlew :app:testDebugUnitTest :app:assembleDebug    # -> app/build/outputs/apk/debug/app-debug.apk
```

`tools/fake-game.html` is level 13 as a web page: open it in Chrome on an emulator to try the installed app.

## Map

| Path | Role |
|---|---|
| `core/` (plain JVM, no Android) | `vision/BoardDetector` screenshot → screws, holes, plates; `vision/LevelBuilder` remembers holes of a level; `solver/Physics` what plates do; `solver/Planner` search; `bot/BotEngine` main loop |
| `core/src/test` | `SimGame` = drawn game with a virtual clock, `World` = its physics (momentum, jams; on purpose not the solver's); `RandomLevels`; `Sweep` / `Trace` (mains, not tests) compare settings / draw a game step by step; `resources/frames`: `f*` level 13 played by hand, `g*` level 15 played by the bot |
| `app/` | `service/` (accessibility, overlay), `MainActivity`, `update/AppUpdater`, `Images` (debug drawing, reports) |

## Game rules (from videos of levels 13 and 15, everything else is an assumption)

- Tap a screw (it lifts), then an empty hole (flies ~170 ms). A hole works only if it is completely visible.
- Color = layer. Plate with 2+ screws is fixed, 1 = swings, 0 = falls. Plates are stopped by plates of the same color and by
  screws that don't go through them; other colors pass.
- A falling plate can get caught on screws or plates of its color and stay there.
- A hole of the board is also free when a hole of the plate over it is in line with it (it looks a bit smaller).
- The countdown starts with the first move: the first plan may take long.
- Never tap outside the board: the buttons at the bottom play ads.

## Don't break

- **Visible = usable**: moves only go to holes that the last screenshot shows (or that the bot itself just emptied).
- **Moves are batched** (`BotEngine.batch`) only if no plate can get in front of the target; the clock is the enemy.
- **Hidden parts**: pieces of one color are joined only if everything between them is covered (`misfit`), and bars are
  extended below other plates to the last screw on their axis (`hiddenEnds`). Without this the bot runs into dead ends.
- **What is seen beats what is calculated**: a plate that lies still although it should swing or fall is held by screws
  hidden below other plates (`LevelBuilder.hiddenPins`) or lies on something (`Level.still`).
- Where loose plates end up is a guess: the planner must keep a hole that is free for sure (`Physics.certain`).
- A stuck level must be played differently next time (`BotEngine.remember`), and never shuffle screws forever.
- The APK is the debug build with `isDebuggable = false`: debuggable, planning took 4 s instead of 0.3 s.
- `takeScreenshot` allows one picture per 333 ms, so don't add screenshots to the loop.
- Overlay windows that let touches through must stay at alpha <= 0.8 (Android 12+ blocks touches otherwise).

## Release (after every finished change, without asking)

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Run the tests, build the APK. It must be signed with this machine's debug keystore (`~/.android/debug.keystore`,
   same as all earlier releases), otherwise phones can't update.
3. Commit, push `main`, `gh release create vX.Y.Z screwbot-X.Y.Z.apk` with VI/EN notes. The app checks
   `releases/latest` whenever it comes to the front.

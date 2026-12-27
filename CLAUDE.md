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
| `core/` (plain JVM, no Android) | `vision/BoardDetector` screenshot → screws, holes, plates; `vision/LevelBuilder` remembers holes of a level; `solver/Physics` what plates do; `solver/Planner` search; `bot/BotEngine` main loop; `bot/Memory` what was learned per level; `bot/Rehearsal` practises a lost level in `bot/World` (the simulated physics, also used by the tests) |
| `core/src/test` | `SimGame` = drawn game with a virtual clock, `RandomLevels`; `Sweep` / `Trace` / `Training` (mains, not tests) compare settings / draw a game step by step / play levels again and again (does it learn?); `resources/frames`: `f*` level 13 played by hand, `g*` level 15 played by the bot, `t*` a tree of discs where 1.2.0 got stuck (`SimGame.tree`), `u*` level 32 that 1.3.0 lost 20 times (`SimGame.level32` is like it). One game says little: compare versions on `SimGame.variant`s that were not used for choosing settings |
| `app/` | `service/` (accessibility, overlay), `MainActivity`, `Experience` (keeps the memory in `filesDir/memory.txt`), `update/AppUpdater`, `Images` (debug drawing, reports) |

## Game rules (from three videos, everything else is an assumption)

- Tap a screw (it lifts), then an empty hole (flies ~170 ms). A hole works only if it is completely visible:
  accepted ones were covered by up to 0.09 screw radii, refused ones from 0.16 on (`BoardDetector.rim`).
- While a plate swings past a hole, a screw can be put in at the right moment (told by the user).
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
- Screws below big discs can be 6-7 radii from the visible part of their plate (`HIDDEN`); without them the bot expects holes
  to become free that never do. Pieces almost too small to see (`crumbs`) only confirm that a plate lies still.
- **Holes free only in the swing** (`Planner.snaps`) are the last resort, when no other move makes progress.
- Where loose plates end up is a guess: the planner must keep a hole that is free for sure (`Physics.certain`).
- **Learning** (`Memory`): a board is the bit mask of its screws plus the number of plates left (screws never leave, so the
  same mask comes back when plates have gone: cutting that out as a detour broke the proven way). After a game, its moves are praised or blamed (most of all the
  last ones before a dead end); the planner pays for blamed moves, and a way that has won is repeated without planning
  (`BotEngine.follow`), in the same rhythm (`Edge.gap`: plates still swing; without it wins are not repeatable). Levels are recognized by size, colors and screws. Holes must keep their numbers, so what is learned
  goes with the hole list of the level. Check changes with `Training`: later attempts must be won more often than the first.
- **Practising** (`Rehearsal`): after a lost game the start of the level is put together from all pictures (`Blueprint`: a plate
  counts as long as its screws haven't been moved), then plan, play it 8 times with random differences, note failures, plan
  again. The best way is stored as `Edge.dream` and followed next time; a way that really won is never replaced by it. If it fails
  in the game it is dropped and the next game is played without one. Measured: `dive` brought most of the gain, practising little.
- **`Planner.dive`** (layer by layer, best N boards kept) solves levels with many screws where `solve` gets lost. The bot
  uses it whenever `solve` finds nothing complete.
- Holes that look covered by a sliver (`maybe`) are tried once: more than half of the "blocked" ones were free.
- Never learn from a guess: only moves seen to have worked are recorded, and a dialog over the board is not a win.
- Everything about one game is cleared in `BotEngine.forget`; leftovers (`visited`!) keep the next game off the proven way.
- When stuck, the bot learns, then waits until the user restarts the level and goes on by itself. Never shuffle screws forever.
- The APK is the debug build with `isDebuggable = false`: debuggable, planning took 4 s instead of 0.3 s.
- `takeScreenshot` allows one picture per 333 ms, so don't add screenshots to the loop.
- Overlay windows that let touches through must stay at alpha <= 0.8 (Android 12+ blocks touches otherwise).

## Release (after every finished change, without asking)

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Run the tests, build the APK. It must be signed with this machine's debug keystore (`~/.android/debug.keystore`,
   same as all earlier releases), otherwise phones can't update.
3. Commit, push `main`, `gh release create vX.Y.Z screwbot-X.Y.Z.apk` with VI/EN notes. The app checks
   `releases/latest` whenever it comes to the front.

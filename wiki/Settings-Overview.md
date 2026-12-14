# Settings overview

Asterwake has settings in three places: the **Settings** page on the home screen, each game's own page (the **...** button on its card, or a long press), and the **in-game panel** that slides over a running game. This page says which place holds what, and which value wins when the same setting is set in more than one.

<!-- TODO screenshot: Home screen with the Settings button and a game card with its ... button -->

## The three places

| Place | How to open it | What it holds | When a change applies |
|---|---|---|---|
| **Settings** (home screen) | the settings button on Home | defaults for every game, plus app-wide items (GPU driver, folders, users, help) | at the next game start |
| **Game page** | the **...** on a game's card, or a long press on it | that one game's values. Tabs: **Performance**, **Game**, **Saves**, **Storage** | at the next game start (a few rows are marked as live) |
| **In-game panel** | swipe in from the right edge, the phone's Back, a long press on the on-screen controls' show / hide button, or a controller (Home, or hold - and +) | the settings that can change while the game runs | at once, and kept for the next start |

Details: [Settings: Performance](Settings-Performance) · [Settings: Game](Settings-Game) · [Settings: Controls](Settings-Controls) · [Settings: Advanced](Settings-Advanced) · [The in-game panel](Side-Panel-In-Game) · [Cheats](Cheats).

## Which value wins

For a setting that exists both globally and per game, the app looks in this order and takes the first value it finds:

1. The value you set for this game (game page or in-game panel).
2. The value the game's profile **recommends for your phone** (see below), when there is one.
3. The default you set in **Settings** on the home screen.
4. The built-in default.

A game page row that follows the lower levels says **Default** (or **Recommended**). A short line on the game page says "For this game only. Default follows Settings."

An `env.txt` file or a game's own environment lines (Advanced > Extra environment) are for testers and win over all of the above. A player does not need them.

## Recommended for this phone

Some games have a **Recommended for this phone** card at the top of the Performance tab. The game's profile can recommend a resolution preset, a GPU driver, an upscaler, a frame rate cap and so on, chosen by what your phone's GPU driver reports (never by a phone's name). The card has two choices:

- **Recommended**: the values the profile gives for your phone. If you changed some of them, the card says "You changed N of these", and picking **Recommended** (after a confirmation) puts those back and keeps your other settings.
- **Custom**: keeps your own values. It changes nothing by itself.

Each row that has a recommendation shows a **Recommended** tag, or **Changed** with a line "Recommended: …" under the value. A game without a recommendation has a **Reset to defaults** button in its place; it makes the game follow the global settings again (the Extra environment lines are kept).

Which games recommend what is on each game's page in [Games](Games).

## What is on the Settings page

| Section | Row | What it is |
|---|---|---|
| Updates | **Check for updates** | shows the version; see [Updates](Updates) |
| Updates | **Update channel** | **Stable** (weekly releases and critical fixes, the default), **Hotfix** (also the small fixes between the weekly ones) or **Preview** (also early builds of bigger changes, for testers); see [Updates](Updates#update-channels-stable-and-hotfix) |
| Updates | **Back up saves before updating** | on (default): before an in-app update installs, every changed save is copied to `save-backups/<title ID>/` next to your games, outside the app's storage; see [Updates](Updates#back-up-saves-before-updating) |
| Updates | **Asterwake on GitHub** | opens Asterwake's project page (releases, news and how to install) in the browser; the same button is in Home's header, left of Settings |
| Appearance | **Language** (the app's own language: Spanish, Turkish, Chinese (Simplified and Traditional), French, Arabic, Polish, Korean, Ukrainian, German, Italian, Brazilian Portuguese, Japanese, Russian, Indonesian, Vietnamese; machine translated, not yet reviewed; "System default" follows the phone), **Theme** (light, dark or the phone's), **Background**, **Home layout** (sideways tiles, a grid with names, or a list), **Card style** (square, portrait or wide cards), **UI sounds**, **My sound** | the launcher's appearance, custom background and focus sounds |
| Appearance | **UI haptics** | on (default): a short buzz when you move between or press the app's own buttons; off: no buzz in the menus. Games' rumble is set apart under Controls |
| Appearance | **Volume** | the app's volume for every game, 0 to 100 % in 5 % steps (100 % by default); a game's page can set its own, and the in-game panel's **Volume** slider changes it while you play. The menus' own sounds follow it too |
| Appearance | **Play with other apps' sound** | off (default): a game takes the sound for itself, so a video or music in another app pauses while you play; on: the game plays beside them (a video in picture-in-picture, music). A phone call still silences the game either way |
| Display | **Overlay** | the text over the game: [Settings: Performance](Settings-Performance#overlay) |
| Display | **Show startup log** | on: the boot log shows over the black screen until the game draws its first frame; off: one "starting" line instead. Crashes still show either way, and the log is always saved ([Troubleshooting](Troubleshooting)). Default off |
| Display | **Debug logs** | on: every log group is written to the game's log (`DM_LOG=all`), as test runs do. Heavier: for testing, not for play. Applies from the next game start. Default off |
| Display | **Companion** (two-screen devices such as the AYN Thor) | the app carries the companions of 28 games and installs them itself (an imported package of the same or a newer version stays); **Import** adds another game's package (a `.dsmod.zip`): while that game runs, its lower screen shows the companion page, and touch there goes to the page while the controller stays with the game. A package with native code asks you to trust its source first. Games without a package keep the **Lower screen** choice |
| Display | **Screen rotation** | [Settings: Controls](Settings-Controls) |
| Controls | **On-screen controls**, **Show / hide button**, **Controller: in-game panel**, **Rumble**, **Xbox button label swap**, **Button mapping** | [Settings: Controls](Settings-Controls) |
| Defaults for all games (closed group; tap to open; each game's page can override them) | **Resolution**, **Frame rate cap**, **Use fast cores**, **Upscaler**, **FSR sharpness**, **Dynamic resolution** | [Settings: Performance](Settings-Performance) |
| Performance and picture | **Frame generation** | [Settings: Performance](Settings-Performance) |
| System | **GPU driver** | [GPU drivers](GPU-Drivers) |
| | **Time of day** | [Settings: Game](Settings-Game#time-of-day) |
| | **Advanced** | every switch with a search box: [Settings: Advanced](Settings-Advanced) |
| | **Shader workers** | Auto shows how many workers the device can use now. It considers available CPU cores, memory and heat. A number sets a lower ceiling. Each start or resume of shader preparation checks the limit again. |
| | **Users** (the round button with your letter at the top right of Home: **Player ID**, **Choose a picture**, **Use an icon instead**, **Miis**: a list where **Create Mii** adds one and **Import Miis** reads another emulator's Mii database or a ZIP holding it; games that ask for a Mii see these), **Folders**, **Storage**, **Keep the screen on while preparing** | [Saves and storage](Saves-and-Storage), [First start and Prepare](First-Start-and-Prepare) |
| Help | **Readiness check**, **Graphics self-test**, **Share log**, **Tester settings** | [Troubleshooting](Troubleshooting) |
| About | build tag, the games this build includes | the list tells you whether your game is in this app |

The text under the Performance and picture rows says: "A game's own settings (tap its tile) override these."

### Tester settings

**Settings > Help > Tester settings** is off by default. For a game that offers **Resolution** choices (such as Ocarina of Time), it shows or hides the rows made for testing: **Advanced** resolution (window and 3D scene set apart), **Upscaler** and **Dynamic resolution**. Values you set while it was on keep applying while the rows are hidden.

## Sources

`GameSettings.java`, `MainActivity.java` (`buildSettings`), `Prefs.java`, `Recommend.java`, `android/README.md` (Recommended settings).

# Settings: Game

The **Game** tab of a game's page holds the options that belong to that game: its own switches, game language, cheats, and for some games time of day or a choice of edition. The speed and picture settings are on the Performance tab ([Settings: Performance](Settings-Performance)); controller settings are in [Settings: Controls](Settings-Controls). These rows apply at the next start unless a row says otherwise.

<!-- TODO screenshot: a game page, Game tab, Game options and Controls sections -->

Rows appear only when the game's profile has them. If this app has no profile for a game at all, its page shows only **Saves** and **Storage**, with a line saying the game is not in this build (Settings > About lists the games this build includes).

## Game data source

For a prepared NUP, the **Performance** tab shows a suggestion. Tap it to open **Storage · NX**. The check runs in the background and looks at the file index for the game version Play uses. It never changes your selection. If the data is already uncompressed, keep the original. A large compressed file makes NX worth testing for partial reads. The suggestion cannot predict frame rate or memory use.

New games use the original files by default. To try NX playback for a prepared single-program game, open **Storage** and look for **Game data source**. Choose a matching NX archive for the same game version, or select **Convert to NX on this device** for an eligible NUP. Keep Asterwake open during conversion and leave space for the new archive and temporary files.

The progress bar shows the share of expected file data processed. It can pause while the converter finishes writing. Asterwake then checks the archive. You can cancel before the switch and keep playing from the original.

Once the archive passes validation, Play switches to NX and keeps using the prepared pack and saves. Keep the original files available. The Play button shows the format on wide screens. On narrow screens, look under the game title.

At the top of **Storage · NX**, tap **Original format** or **NX** to choose the source for the next launch. Switching keeps both copies and requires no conversion. The conversion button stays hidden until you remove the selection through **Manage NX archive…**. Removing the selection deletes an app-created copy and leaves a file you chose elsewhere intact.

## Switch 2 Edition

- **What it does:** shown for a game that has a Switch 2 Edition in the dump (Super Mario Bros. Wonder, `040015100B514001`). **Off:** Play starts the Switch game. **On:** Play starts the Switch 2 Edition, which has its own pack.
- **When to toggle:** when you want the edition. The save is shared between the two.
- **What to expect:** the edition needs a dump folder that holds it; a `.nup` has only the original program (see [First start and Prepare](First-Start-and-Prepare)).
- **Default:** off.

## Shaders while playing
- **What it does:** a Switch 2 game builds missing shaders on the phone while you play, with a "Building shaders" label ([Live shader building](Live-Shader-Building)). It is on the game's page under **Advanced** and applies at the next start.
- **When to toggle:** off if you want the game to wait for a complete shader library (a Prepare of all shaders, or an imported library) before it starts.
- **Default:** on.

## Predict unseen pipelines
- **What it does:** guesses the graphics pipelines of places you have not visited yet and builds them once, in the *Compiling pipelines* screen when the game starts, so a first visit stutters less. Uses up to 1 GB of storage and almost no memory.
- **When to toggle:** on if first visits to new areas stutter; off to start faster (only recorded pipelines are built).
- **Default:** off.

## Game options

### Full vegetation
- **What it does:** Ocarina of Time (`0400486024DEC000`) only. **On:** all grass and foliage. **Off:** less grass and foliage, less GPU work.
- **When to toggle:** turn it off if the game is too slow. The game's page recommends it off on a phone with Qualcomm's driver (see the Recommended card).
- **Default:** on, unless the recommendation says otherwise.

### Hidden layers off (Experimental)
- **What it does:** skips drawing layers that the picture covers anyway ("Skips layers drawn over later"). Off: "Draws every layer".
- **What to expect:** the layers were judged hidden by eye in a few places only; expect mistakes. Shown for Ocarina of Time.
- **Default:** off.

### The game's own switches
Ocarina of Time has these, each with a line saying what it does. They apply at the next start. A row that needs the game's code patched shows "Needs Prepare again: patches the game's code (Storage > Prepare again)" until you run Prepare again.

| Row | What the app says | Notes |
|---|---|---|
| **Max resolution** | Keeps the 3D scene at full size: sharper, more GPU work. Best with Resolution > Quality | turns on Texture pool ×2 with it |
| **Texture pool ×2** | Twice the game's starting graphics memory. Max resolution needs it | |
| **Unlocked frame rate** | Game logic follows real time, so speed holds when fps changes. Does not raise fps | |
| **Keep cave walls (Qualcomm)** | Fixes walls and rocks that vanish on Death Mountain Trail with Qualcomm's driver. Costs GPU time on some phones, try it if you see holes. No effect on Turnip | |

Default for all: off. See the game's page in [Games](Games) for the current state.

### Cheats
Every game has a **Cheats** switch (Experimental, off by default) and a **Cheat files** sheet, where you import Atmosphère-format `.txt` files for the game's build. Ocarina of Time and Fire Emblem: Fortune's Weave also come with a file of their own. See [Cheats](Cheats).

### Link Play
- Pokémon Pokopia (`0400A3A01EE4C000`) has a **Link Play** row: an opt-in way for the phone to join a world hosted on a PC (in Recompia). You enter the host's IPv4 address, and for Internet / Tailscale its room code. It applies at the next start; the choices are **Off**, **Join PC host** (shown as **Join PC host - same Wi-Fi** or **Join PC host - Internet / Tailscale**) and, experimental, **Host a world**, where this phone hosts and shows its address (see [Multiplayer](Multiplayer)). In the game you then use PC > Link Play > Local connection > Visit.

### Online events (Pokopia, experimental)
- **What it does:** Pokémon Pokopia (`0400A3A01EE4C000`) only. Tells the game it is online (the network clock too), so events that need a connection the first time, such as Apples to Applin (2026-11-16 to 2026-12-01), can start. Nothing is sent: no network is used.
- **What to expect:** some events start, not all (the game checks more than we answer). It shows only on the game's page, not in the in-game panel. Applies at the next start.
- **Default:** off.

### Mods (experimental)
- **What it does:** every game. Imports a mod as a .zip: replacement data files (text, textures, a translation) apply at the next start; code mods (`exefs/`, `exefs_patches/` .ips) apply after **Build with mods**. See [Mods](Mods).
- **Default:** none installed.

### Console mode
- **What it does:** starts the game as on a docked console (**Docked**) or in the hand (**Handheld**), Switch 1 and Switch 2 games alike; a Switch 2 game's graphics scale follows the mode. In games whose **Resolution** sizes are the console's own docked and handheld outputs (Mario Kart World, Mario Tennis Fever, Splatoon Raiders, Ocarina of Time), Docked starts the game at its smallest docked size (2560x1440) and Handheld at its largest handheld size (1920x1080), whatever Resolution says; Resolution's quality presets keep their 3D scene. Fast Fusion has no Console mode row: its Resolution is already **Docked** or **Handheld**. Applies at the next start.
- **When to toggle:** Handheld for a lighter picture and a higher frame rate; Docked for the sharper picture (more GPU work), or for features a game offers only docked.
- **Default:** the mode the game's Resolution starts it in, else its profile's: Docked, or Handheld where the profile says so (Ocarina's Resolution presets are all handheld).

### Game language
- **What it does:** the language the game starts in. **Phone's language · …** (the default) follows the phone when the game offers that language, else English (US); or pick one of the game's own languages. The list is the game's own.
- **When to toggle:** if the game shows the wrong language, or you want it in another one.
- **Default:** the phone's language.

### Volume
- **What it does:** this game's sound volume, 0 to 100 % in 5 % steps. **Default** follows the **Volume** on the Settings page; the in-game panel's **Volume** slider changes it while you play and keeps it for this game.
- **When to change:** a game much louder or quieter than the others.
- **Default:** the Settings page's Volume (100 %).

### Cover image
- **What it does:** **Set cover image** lets you use your own picture as the game's tile on Home and on its page. Pick a picture, then move it under the square frame (drag, pinch to zoom; with a controller the D-pad or left stick moves, L1 / R1 zooms, A confirms, B cancels) and tap **Use this**. **Reset cover** goes back to the game's own picture.
- **Where it is kept:** a small copy (at most 1024 px) inside the app. Your picture file and the game's files are not changed.
- **Default:** the game's own picture.

### Time of day
- **What it does:** for a game whose day and night cycle follows its clock (Pokopia), **Pick a date and time…** gives the game that time at its next start, or **The phone's clock** (default). The phone's own clock is never changed. It is one setting for the app, in Settings > System as well as on the game's page.

## Controls on this tab

Rumble, Button mapping, Motion sensitivity and Xbox button labels are described in [Settings: Controls](Settings-Controls).

## Sources

`GameSettings.java`, `CheatsUi.java`, `LinkPlay.java`, `GameLanguage.java`, `TimeOfDay.java`, `Edition.java`, `dm/games/0400486024DEC000/game.tsv` (`option` rows), `Profile.java`.

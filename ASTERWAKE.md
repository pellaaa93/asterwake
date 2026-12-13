# Asterwake

Asterwake is an Android player fork of [Banana Native v0.3.51](https://git.eden-emu.dev/moceure/BananaNative). The default APK includes the Android game profiles listed in [gradle.properties](android/app/gradle.properties). Ocarina of Time and Kirby Air Riders have additional settings tested on the Snapdragon 8 Gen 2 AYN Thor with Adreno 740. The fork installs alongside upstream as `dev.asterwake.android` and keeps its own saves and caches.

**Asterwake 1.0.0** is the APK `asterwake-1.0.0.apk` (Android version code 218), built from the source tagged `v1.0.0`. See [what was measured and current limits](README.md#measured-on-the-thor).

## First launch

Install the [signed Asterwake preview APK](https://github.com/Link-248/asterwake/releases), select **Add game**, and pick your own game: the file picker opens at once. Pick a `.nup` or `.nsp`, or any file inside a dump folder to add that folder. Without All files access the app asks for it first. Android’s single-file picker can read a supported .nup in place. For a recognized Switch 2 build, the app prepares the pack and translates the profile’s shaders from the game on the device. A Switch 1 game (title ID `0100…`) or an unlisted Switch 2 game gets a generated profile, then the same Prepare. The Prepare card shows the step, elapsed time and, once the rate is steady, the time left; Prepare can be paused and resumed.

A game without an icon of its own gets one from the internet: Asterwake asks tinfoil.media for the title ID’s icon (Ocarina of Time uses a fixed IGDB cover), with a fixed User-Agent and no cookies, and keeps it in app storage. Offline, no icon is shown.

### Import an encrypted Switch NSP

Tap the key icon in the top-right corner of Home and select your own console’s `prod.keys`. Asterwake keeps a private copy on the device and reuses it for future imports, including after a restart. Tap the same icon to replace the file.

Use **Add game** to pick your original Switch base-game NSP, then tap **Decrypt NSP**. If you picked an encrypted NSP before importing keys, the app offers to import them and continues decryption once they are saved. Asterwake writes a separate `.nup` in app storage. Allow room for the decrypted files as well as the prepared pack.

The importer supports NCA3 base games and ordinary DLC with standard AES-CTR sections, including NCAs protected by common tickets. For a game that needs an update, import a complete plaintext snapshot of that version. Asterwake checks the game and build when the converted package enters the normal **Prepare** flow.

### Play and prepare shaders

On Play, the GPU prepares this title’s known pipelines before gameplay advances. A progress screen covers the preparation hold, and the guest game clock is frozen during it. The default hold has no time limit, so a cold cache can take several minutes; a warm launch reuses compatible driver data. A title with no starter recipes learns them on its first play. Each game keeps its own list. The Vulkan header and shader-library stamp determine which compiled data the driver can reuse. New pipelines discovered during play can still cause a pause.

On the tested Thor, Ocarina uses the included Turnip driver and a native 30 FPS cap with SGSR1 upscaling. The field preset renders at 960 × 540 for 1280 × 720 output. The app can keep the second screen quiet during play. The launcher’s game settings still allow manual driver and display choices.

The initial Ocarina of Time library selection names 4,939 shader keys. Asterwake 1.0.0 includes 5,596 starter pipeline recipes for Ocarina of Time. The Vulkan shader-library pass rewrites eligible raw-load vertex shaders to avoid repeated memory-table lookups. The 47 earlier shader transformations apply only when original module digests match, including compatible older libraries. The original and resulting digests are verified before an edit is applied; transformed modules whose input digests differ pass over those edits. New shaders and pipeline combinations can still appear as play progresses. The driver compiles its own cache for this device. Scene streaming and expensive draws can still cause slow frames.

Background pipelines are on for every game by default: a draw whose pipeline is new is skipped for a few frames while the pipeline is made in the background, and a pass into a texture the game keeps still waits. A game’s recommendation or an explicit change to its Background pipelines setting takes precedence. First visits can still pause where a pass must wait. Preview 9 includes 3,805 build-matched starter recipes for Kirby Air Riders 1.3.3. On the tested Thor and bundled Turnip driver, Kirby defaults to bilinear upscaling, a 30 FPS limiter, whole graphics pipelines, and texture-pool file backing. The importer translates the player's dump with the current material fix. An existing older library can be rebuilt through the game's shader settings. Kirby remains experimental; Preview 9 fixes its race slowdown, track lighting and shadow issues and pale menu video. Build-specific shader edits, visual settings and driver selection stay with the profile and hardware for which they were checked.

## Build

Use the upstream launcher’s [Android build prerequisites](android/README.md). Build the native preparation stage with `android/ondevice/build.sh /path/to/work all`. The stage contains Python for Android, the shader translator, validator, and packer. The release build checks that the translator matches the source tree.

Set `NX_PACK_STAGE` to the stage directory and `NX_THOR_DRIVER` to the Turnip zip that `android/tools/thor-turnip/universal/build-universal.sh` makes: Mesa commit `c5ef4bd` with Adreno 6xx to 8xx support and `quickcap.patch`, which stops the shader optimizer after two rounds for the pipeline libraries a draw waits on. Gradle checks the driver’s SHA-256 before packaging it; a rebuild needs its new SHA-256 in `build.gradle`. See the [Mesa licensing information](https://docs.mesa3d.org/license.html).

Set `NX_SIGN_STORE`, `NX_SIGN_ALIAS`, and `NX_SIGN_PASS` in the build environment. Keep the release keystore and password outside the repository and maintain a protected backup. Official builds verify that the signing certificate matches the first published APK. Its public SHA-256 fingerprint is `86c2e8eda842acc227dd09b954921f5f6fdd52f66935470636e8d0b2d280f6b0`. Keep the package ID and signer across releases so Android can update the app in place.

```sh
cd android/app
./gradlew -PnxLive=true -PnxLsfg=true \
  -PnxVersion=1.0.0 -PnxVersionCode=218 -PnxReleaseKind=major apk
```

The APK appears in `android/app/out`. Asterwake 1.0.0 includes the optional LSFG component; the reported native-FPS comparisons used frame generation off. See [Android licensing](android/NOTICE.md). Increment the Android version code for each update. Install Asterwake updates manually from this repository’s release page. Asterwake 1.0.0 still uses the upstream in-app update checker; it is not an Asterwake release feed.

Default play writes no informational log lines. Turn on Settings › **Debug logs**, or put `DM_LOG=all` (or a list of groups) in `env.txt`, to log again (a `DM_LOG` line in `env.txt` or the game's extra environment wins over the setting); the `logs` and `switches` control commands list and change log groups and switches while a game runs.

## Maintain the fork

The original fork point is v0.3.43 (`af1ed5967cfdca16b6908bb738503c6d8b0d101f`). Asterwake 1.0.0 is built from the source tagged `v1.0.0`; Preview 9 from `v0.3.51-aw131`; Preview 8 from `v0.3.51-aw82`. Preview 7 incorporated upstream v0.3.51 (`ba6094da`); the frozen aw52 source is tagged `v0.3.51-aw52` at `ee801b3b50c1fb7fdf22928bdfc2fb080d93d0d6`. The APK is the previously tested signed build, whose embedded build base is `3b39ef63`; the tag preserves the available aw52 working source. This is not a claim that a clean rebuild is byte-for-byte identical. Keep the private repository as `origin` and add the original project as `upstream`. Integrate upstream updates on a separate branch and check the Android build, shader translator compatibility, cold import, and gameplay before updating the player branch. The bundled pipeline recipes describe observed draw states. Keep game dumps, saved games, translated shader libraries, device driver caches, and signing keys outside Git.

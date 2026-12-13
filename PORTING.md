# Porting to a new Minecraft version

Most of CraftSync doesn't know Minecraft exists: the sync engine (`src/main/java/.../sync` and `.../github`) is plain Java with JGit and Gson, and its tests run without the game. Only the client glue in `src/client/java/.../client` and the two mixins touch Minecraft code, so that is where a port happens.

## 1. Bump the versions

Take the new values from <https://fabricmc.net/develop/> and put them in `gradle.properties`:

```properties
minecraft_version=26.4
loader_version=...
fabric_api_version=...+26.4
loom_version=...
```

Then in `src/main/resources/fabric.mod.json`, widen or move the `"minecraft"` range (`"~26.4"`), and the `"java"` requirement if Mojang changed it. If the Java version changes, also update `options.release` and `java {}` in `build.gradle` and `JAVA` at the top of `.github/workflows/release.yml` and `build.yml`.

## 2. Build and fix what moved

```bash
./gradlew genSources   # decompiled Minecraft sources, to look up the new names and signatures
./gradlew build        # compiles everything and runs the tests
```

Compile errors will only be in the client code. The usual suspects, by how often they break:

- **Screens and widgets** (`SyncScreen`, `LoginScreen`, `ProgressScreen`, `PauseMenuButton`, `MenuButtons`, `ActivityIndicator`): GUI classes and render methods are renamed most often.
- **Mixins** (`client/mixin/`): `WorldOpenFlowsMixin` hooks `WorldOpenFlows.openWorld(String, Runnable)` and `WorldListEntryMixin` hooks `WorldSelectionList.WorldListEntry.extractContent`. If a target method was renamed, the game crashes at startup with a mixin error naming it.
- **Server hooks** (`CraftSyncClient.game`): `MinecraftServer.saveEverything` and `getWorldPath`.

Never copy a snippet written for another Minecraft version: check the real signature in the decompiled sources.

## 3. Test in game

```bash
./gradlew runClient
```

Check the whole loop once: log in, sync a world, play, close, then on a second game folder (or after deleting the world) download it and see the same world. Open the pause menu and press **Upload now**.

New screenshots for the website and the mod pages, once the screens changed:

```bash
cp ~/.minecraft/config/craftsync*.* build/run/clientGameTest/config/   # a logged-in account
./gradlew runClientGameTest                     # English, in build/run/clientGameTest/screenshots
TOUR_LANG=fr_fr ./gradlew runClientGameTest      # French
```

The tour uploads a few demo worlds to that account: delete their `worlds/…` branches afterwards.

## 4. Release

1. Set `version` in `gradle.properties` (for example `0.3.0`).
2. Add a `## 0.3.0` section at the top of `CHANGELOG.md`: it becomes the release notes everywhere.
3. Commit, then tag and push:

```bash
git tag v0.3.0
git push origin main v0.3.0
```

The `Release` workflow builds, runs the tests and publishes the jar on GitHub, Modrinth and CurseForge, with the Minecraft version read from `gradle.properties`. It needs two repository secrets, `MODRINTH_TOKEN` and `CURSEFORGE_TOKEN` (Settings → Secrets and variables → Actions). If one platform fails, re-run just that job from the workflow page.

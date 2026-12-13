<div align="center">

<img src="src/main/resources/assets/craftsync/icon.png" width="128" alt="CraftSync icon">

# CraftSync

**Your singleplayer Minecraft worlds, on all your computers.**<br>
Play on one PC, pick up on another: same map, same inventory, same everything.

[![Minecraft 26.3](https://img.shields.io/badge/Minecraft-26.3-62B47A?style=for-the-badge)](https://www.minecraft.net/)
[![Fabric](https://img.shields.io/badge/Fabric-0.19.5+-DBB68B?style=for-the-badge)](https://fabricmc.net/)
[![Java 25](https://img.shields.io/badge/Java-25-E76F00?style=for-the-badge)](https://adoptium.net/)
[![MIT](https://img.shields.io/badge/license-MIT-5865F2?style=for-the-badge)](LICENSE)<br>
[![Modrinth](https://img.shields.io/badge/Modrinth-CraftSync-1BD96A?style=for-the-badge&logo=modrinth&logoColor=white)](https://modrinth.com/mod/craftsync)
[![CurseForge](https://img.shields.io/badge/CurseForge-CraftSync-F16436?style=for-the-badge&logo=curseforge&logoColor=white)](https://www.curseforge.com/minecraft/mc-mods/craftsync)

[**Website**](https://vassilidev.github.io/CraftSync/) · [**Modrinth**](https://modrinth.com/mod/craftsync) · [**CurseForge**](https://www.curseforge.com/minecraft/mc-mods/craftsync) · [**GitHub release**](https://github.com/vassilidev/CraftSync/releases/latest) · [**Report a bug**](https://github.com/vassilidev/CraftSync/issues/new) · [Français](https://vassilidev.github.io/CraftSync/fr/)

</div>

---

CraftSync is a client-side Fabric mod that keeps your singleplayer worlds in sync through a **private GitHub repository** on your own account. Every time the game saves, what changed is uploaded in the background. When you open the world on another computer, the latest version comes down first, then the game starts.

No Realms subscription, no server, no USB stick, no git to install.

<p align="center">
<img src="docs/img/shots/craftsync-screen.webp" width="49%" alt="The CraftSync screen: worlds on this computer and online">
<img src="docs/img/shots/world-list.webp" width="49%" alt="A cloud next to each synced world in the Singleplayer list">
<img src="docs/img/shots/pause-menu.webp" width="49%" alt="Upload now in the pause menu">
<img src="docs/img/shots/uploading.webp" width="49%" alt="Upload progress in the pause menu">
</p>

## 🎮 How it works

| | Step | What you do |
|:-:|---|---|
| **1** | 🔑 **Connect GitHub** | In the Singleplayer menu, click the ☁️ cloud at the top, next to the search box. The mod walks you through it, once per computer. |
| **2** | ☁️ **Pick your worlds** | Click **Sync** next to a world. A small cloud shows up next to its name. |
| **3** | ⛏️ **Play** | That's it. On your other computer, open CraftSync and click **Download** next to the world. |

## ✨ Features

<table>
<tr>
<td width="50%" valign="top">

**🪄 Invisible**
- Uploads on every save: autosave, pause menu, quitting
- Only what GitHub doesn't have yet is sent
- **Upload now** in the pause menu when you want to be sure
- A small cloud with a percentage while it uploads

</td>
<td width="50%" valign="top">

**🧱 Identical everywhere**
- Map, chests, inventory, XP, advancements, stats
- Snapshot taken right after a full save, never a half-written file

</td>
</tr>
<tr>
<td valign="top">

**🛡️ Nothing lost**
- Still open on the other computer? You get a warning first
- Played on both? Pick which one to continue, the other is kept as its own world
- Your last 10 sessions stay as restore points
- Offline? Play anyway, it uploads next time

</td>
<td valign="top">

**🔐 Private**
- Worlds live in a private `craftsync-worlds` repository on **your** account
- The mod creates it on first login
- Your login token stays on your computer, in `~/.craftsync/` (`$XDG_DATA_HOME/craftsync/` on Linux when set), readable by your account only and never in the game folder: sharing your modpack doesn't share it
- Your login only reaches the `craftsync-worlds` repository: the GitHub app you create is installed on it alone, can only read and write its files, and CraftSync refuses an app that reaches anything more, checked again at every start. Its token expires after 8 hours and renews itself. Logging out removes it from your computer; to revoke it, go to your GitHub settings, under Applications

</td>
</tr>
</table>

## 📦 Install

You need **Minecraft 26.3**, **[Fabric Loader](https://fabricmc.net/use/installer/) 0.19.5+** and **[Fabric API](https://modrinth.com/mod/fabric-api)**.

1. Download CraftSync from [Modrinth](https://modrinth.com/mod/craftsync), [CurseForge](https://www.curseforge.com/minecraft/mc-mods/craftsync) or the [latest GitHub release](https://github.com/vassilidev/CraftSync/releases/latest) and drop the `.jar` into your `mods` folder. Launchers like Prism, Modrinth App or the CurseForge app can install it for you.
2. Start the game, open **Singleplayer** and click the ☁️ cloud next to the search box. No world yet? A cloud button sits in the top right of the **Create World** screen.
3. The first time, the in-game guide helps you create your private repository and a small GitHub app limited to it (about three minutes), then log in. Use the same Client ID on all your computers. Every step is shown with screenshots in the [illustrated setup guide](https://vassilidev.github.io/CraftSync/setup.html) ([en français](https://vassilidev.github.io/CraftSync/fr/setup.html)).

<details>
<summary><b>Why a GitHub app?</b></summary>
<br>

Logging in uses GitHub's device flow: the mod shows a code, you approve it on github.com, and the mod never sees your password. The app belongs to you, so nobody else's credentials are involved, and it is installed on your worlds repository alone: CraftSync can't see or touch anything else on your account. You can revoke access at any time in your GitHub settings, under **Applications**.
</details>

## ❓ FAQ

<details>
<summary><b>Do I need Realms or a server?</b></summary>
<br>

No. Your world stays a normal singleplayer world on each computer: CraftSync only carries it from one to the other through your free GitHub account. Realms is a paid subscription and doesn't run Fabric mods.
</details>

<details>
<summary><b>What if I play on both computers at once?</b></summary>
<br>

The mod tells you the world is open elsewhere. If you play anyway, the two games split, and next time you open the world you choose which one to continue. The other one is never deleted: it's kept as its own world in your list.
</details>

<details>
<summary><b>How much space does it use on GitHub?</b></summary>
<br>

Roughly the size of the world, plus what changed in your last 10 sessions. While you play, a copy goes up every 15 minutes and replaces the previous one; GitHub frees the space of replaced copies on its own schedule, so the repository can look bigger for a while. GitHub recommends staying under 1 GB per repository, which is plenty for a typical survival world.

On your computer too: CraftSync keeps a copy of the last version of each synced world in `.minecraft/craftsync`, so a 2 GB world takes about 4 GB of disk.
</details>

<details>
<summary><b>Can I roll back to an older version?</b></summary>
<br>

Yes, from the game. In the CraftSync menu, the clock next to a synced world lists its last sessions online: pick one and click "Bring back". It becomes the latest version on every computer, and the one it replaces stays in the list, so you can always come back to it.

Put a backup back in the world folder yourself? CraftSync notices it's older than the last version it had, and asks which one you continue instead of replacing it.
</details>

<details>
<summary><b>Under the hood</b></summary>
<br>

- Each world is a `worlds/<name>` branch of your private repository, and each play session becomes a single commit, so saves from the same session replace each other instead of piling up.
- Transfers use git over HTTPS ([JGit](https://github.com/eclipse-jgit/jgit) is bundled) with a conditional push: GitHub rejects it if the other computer uploaded in the meantime, so conflicts are always caught.
- Right after a save, chunks are flushed to disk and changed files are copied before the game resumes. The upload then runs on a background thread.
- Downloads land in a temporary folder first, so a dropped connection never leaves a half-updated world.
</details>

## 🛠️ Building from source

```bash
./gradlew build       # jar in build/libs/
./gradlew runClient   # dev client with the mod
```

Requires Java 25. To skip the in-game setup in your own builds, put your GitHub app's Client ID in a git-ignored `local.properties`:

```properties
github_client_id=Iv23li...
```

## 📄 License

[MIT](LICENSE). Pull requests and bug reports are welcome.

Bundled: [JGit](https://github.com/eclipse-jgit/jgit) (Eclipse Distribution License 1.0) and [JavaEWAH](https://github.com/lemire/javaewah) (Apache 2.0).

<sub>CraftSync is not an official Minecraft product and is not approved by or associated with Mojang or Microsoft.</sub>

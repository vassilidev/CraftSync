# Changelog

## 0.3.6 - 2026-12-13

- **A lost connection no longer blocks everything**: when nothing goes through for 30 seconds during an upload, it stops and goes up later, instead of hanging until the game is closed by force; "Cancel" now stops it at once
- "Send" in the CraftSync menu can be cancelled while it checks the world, instead of waiting with no way out
- **Quit Game waits for the upload**: quitting from the title screen while a world is still going up shows its progress and quits once it's done, or at once with "Quit anyway"
- A world stays marked as open on another computer until that game closes it, however long ago it last saved: the warning no longer depends on both clocks agreeing
- Bringing back an older version is refused while the world is open on another computer, which would split it in two
- The checks before opening a world from another computer (newer Minecraft, missing mods) also apply when you pick its version after a conflict, and when the latest version is already here; mods that add biomes, structures or dimensions are named too, and a mod installed here under any name no longer counts as missing
- Snapshots during play go up every 15 minutes instead of every minute: much less space and bandwidth used on GitHub. What isn't up yet goes up when the world closes
- The list of synced worlds and the version each folder holds now live beside your login, outside `.minecraft/craftsync`: clearing that cache no longer makes worlds look foreign. The old files are moved at the first start
- A change that can't go up at startup because the world also changed elsewhere says so, instead of only writing it in the log
- A world downloaded from the online list records its version under its own folder, not the temporary download one
- An app also installed on an organization gets a message naming it and what to do, instead of "can reach other repositories"
- The online world list reads at most 8 worlds at a time
- The CraftSync menu fits narrow screens and big interface sizes: a long message no longer pushes a world's buttons off the screen, and a long name is cut instead
- A world whose repository no longer holds it (synced with another account, or a repository made again) says so in those words

## 0.3.5 - 2026-12-13

- **Go back in time**: the clock next to a synced world in the CraftSync menu lists its last sessions online. "Bring back" makes one the latest version on every computer, and the one it replaces stays in the list
- **GitHub App only**: logins made with an OAuth app, which could reach every repository of the account, are removed at startup with a message; set up your GitHub app once (or paste its Client ID if it already exists), your worlds stay as they are
- A backup put back in a world folder is noticed: instead of replacing it with the latest version, the game asks which one you continue, and keeps the other as its own world
- Each version online records the Minecraft version and the content mods that saved it: opening a world saved by a newer Minecraft asks you to update first, and missing mods are named before you open it
- Changes that didn't go up before the game closed are sent at the next start, without waiting for the world to be opened again
- A world deleted online stops syncing on each computer, with a message, instead of being uploaded again
- A world copied from another game folder, or made from a zip, never passes its changes off as this computer's progress: you choose, as when both sides changed
- Offline, saves no longer copy the world for nothing: the game checks for the network in the background and uploads as soon as it's back
- The world folder itself can be a link (to a bigger disk, say); cache folders such as Distant Horizons' are left out with everything in them; a pipe or device file in a world stops its upload with a message
- The login is checked again at every start: a worlds repository made public logs you out with what to fix. A refusal from GitHub that isn't confirmed, or a login renewed by another game, no longer logs you out
- A first upload cancelled just after it landed keeps the world synced; old versions keep their dates when the history is trimmed, which now waits for 5 more sessions; the local cache cleanup shows in the activity indicator
- New icon, centered

## 0.3.4 - 2026-12-13

- A link inside a world, or a junction on Windows, now stops its upload with a message naming it, instead of being skipped: its files no longer count as deleted on your other computers
- On Windows, only folders that really lead somewhere else count as links: deduplicated or cloud folders are not refused
- Copying a world leaves Windows junctions out, like links
- The daily cleanup of the local cache keeps the last hour, which another game open on the same folder may still need
- On Windows, a read-only file in a world no longer blocks the cleanup after a download
- The tests also run on Windows, with a real junction

## 0.3.3 - 2026-12-13

- The GitHub app is refused when it can reach any repository besides your worlds one, or has more permissions than its files, and this is checked again at every start: the game logs you out and says what to change
- Two games open on the same game folder no longer clear each other's locks in the local cache
- On Windows, a folder junction inside a world is treated like a link: never followed, never emptied
## 0.3.2 - 2026-12-13

- A world downloaded for the first time onto a saves folder on another disk can no longer, after a crash, look like a whole world: level.dat now comes last
- The worlds online are read on their own threads, without holding the ones the game and other mods share
- A world with a very long name gets a shorter name online, which GitHub and the local cache can always store
- Errors in the game log no longer show your GitHub account name, handy when you post the log to ask for help

## 0.3.1 - 2026-12-13

- Setting up another computer: a "Find my Client ID" button at the top of the guide opens the list of your GitHub apps, where you copy the Client ID made on your first computer

## 0.3.0 - 2026-12-13

- **Security**: CraftSync now logs in through your own GitHub app, installed on your `craftsync-worlds` repository alone. It can't see or touch anything else on your account, and its login expires after 8 hours and renews itself while you play. A login from an older version keeps working, and the CraftSync menu offers to switch in three minutes
- A new in-game guide opens each GitHub page already filled in, and an [illustrated guide](https://vassilidev.github.io/CraftSync/setup.html) shows every step with screenshots
- "Log out" now offers to revoke CraftSync's access on GitHub too
- Your own git hooks and git settings (from `~/.gitconfig`) no longer run or apply when CraftSync uploads
- Opening a world offline no longer stops syncing for the whole game: it tries again at each save, and "Upload now" works once you're back online
- A world downloaded for the first time is put together aside and moved in at once: a crash during the download no longer leaves half a world
- A closed world is read again if a tool writes to it during the upload, so a half-written file never goes online
- A lock left by a crash no longer blocks the uploads of a world
- Files on disks that keep dates to the second (FAT32 USB sticks, some network shares) are checked again when they were just written
- Long downloads and uploads from the CraftSync menu can be cancelled
- The list of worlds online loads faster, and one world that can't be read no longer hides the others
- The CraftSync menu and the world list no longer stutter with big worlds
- Renaming a world in the game renames it on your other computers
- If your repository is deleted or renamed, or your app can no longer open it, CraftSync says so and what to do
- "Upload now" no longer says "up to date" when changes prepared in the background were still waiting
- A map shipping a paused CraftSync state can no longer resume syncing to a branch your repository doesn't have
- A damaged login file now reads as logged out instead of a login that fails

## 0.2.9 - 2026-12-13

- Cleaning up a world's old versions online can no longer, in a rare timing, replace a version another computer had just uploaded: GitHub now checks and moves the branch in one step

## 0.2.8 - 2026-12-13

- **Security**: a map downloaded from the internet could pass for one of your synced worlds, even by naming your account, and go into your repository. CraftSync now only trusts the worlds this game synced itself, or ones your repository already has
- **Security**: such a map could also overwrite a file outside of it through a link, or create one through a made-up branch name. Links are now removed, and only branch names CraftSync makes are accepted
- A world turned on offline, with a login from before 0.2.5, no longer reads as another account's world later
- A crash while saving your login no longer logs you out
- A world turned on before this version but never uploaded, or whose copy online was deleted, asks to be turned on again

## 0.2.7 - 2026-12-13

- Opening a world synced before 0.2.5 by someone else's account no longer hangs on "Checking": it opens as a world that isn't synced, and a message says why. Upload and Download on it show that message too

## 0.2.6 - 2026-12-13

- "Stop syncing" right after closing a world waits for its last upload, which could otherwise turn sync back on
- A world someone shares with you, synced before 0.2.5 by their account, no longer goes into your repository
- A downloaded map holding a broken CraftSync journal opens again: only synced worlds replay it, and never on a folder
- Copying a world in a conflict skips links, and CraftSync's own files whatever their case
- An upload in parts that ends up refused deletes the parts it sent
- A late reply to a request made before you logged in again no longer logs you out

## 0.2.5 - 2026-12-13

- Worlds are tied to your GitHub account's id, not its name: renaming the account no longer makes them look unsynced. A login from an older version picks up the id at the next game start

## 0.2.4 - 2026-12-13

- On Mac and Windows, a repository could still put CraftSync's own state file in a world by writing its name in capitals: names are now compared whatever their case
- An empty or relative `XDG_DATA_HOME` is ignored, as the XDG spec says: the login no longer lands in the game folder
- A world folder someone shares with you no longer syncs to your account on its own: it shows as not synced, and turning sync on gives it its own place in your repository
- A world with more than 2 GB to upload goes up in several parts instead of being refused
- Logging out while an upload runs asks you to log in again instead of showing a generic error

## 0.2.3 - 2026-12-13

- **Security**: opening a world, even a map downloaded from the internet, could make CraftSync delete or write files outside of it. Everything it restores now stays inside the world folder
- Shared a modpack with CraftSync 0.2.1 or earlier? Its `config/craftsync.json` held your login: revoke CraftSync in your GitHub settings, under Applications, then log in again
- Linux launchers that set `XDG_DATA_HOME` (Flatpak) keep your login in `$XDG_DATA_HOME/craftsync`
- A file name Windows can't use, in a world made on a Mac or Linux, is now explained as such instead of warning about your GitHub account
- A lost upload reply followed by an offline save no longer ends in a false "changed elsewhere"
- A repository can no longer put CraftSync's own state files into a world, and an unrelated error never logs you out

## 0.2.2 - 2026-12-13

- Your GitHub login now lives in a `.craftsync` folder in your user folder, readable by your account only, instead of the game's `config` folder: sharing a modpack can no longer share it. It moves there by itself
- The world list shows just the cloud button, next to the search box
- Turning sync on from the pause menu no longer freezes the game while the world is copied
- A world GitHub can't take (a file over 100 MB, or more than 2 GB to upload at once) now says so clearly instead of failing again at every save
- An online version with a file name pointing outside the world folder is refused: nothing is written
- Logging in refuses a `craftsync-worlds` repository that is public
- A busy GitHub no longer erases your Client ID
- Fixes: a rare false "changed elsewhere" after two failed uploads in a row, a broken world info file online, a proxy asking for its password logging you out

## 0.2.1

- The mod's page in Mod Menu links to the website, Modrinth, CurseForge and bug reports
- Under the hood: the sync engine is now separate from the game and covered by automated tests (two computers sharing one repository). Nothing changes in how it works

## 0.2.0 - 2026-12-13

- One clear CraftSync screen: worlds on this PC, then worlds online
- **Upload now** in the pause menu, with the progress
- Much faster uploads: only what the repository doesn't have yet is sent
- The game always closes quickly, even during an upload
- A folder copied by hand is never mistaken for the synced world

## 0.1.0 - 2026-12-12

First release, for Minecraft 26.3 with Fabric Loader 0.19.5+ and Fabric API.

- Your singleplayer worlds stay identical on all your computers, through a private GitHub repository on your account
- Uploads after every save, downloads the latest version before you play
- Never uploads over a newer game: if a world was played on two computers without syncing, you choose which one to continue and the other is kept as its own world
- Works offline, uploads next time

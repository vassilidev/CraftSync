# Changelog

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

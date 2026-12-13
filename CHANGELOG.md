# Changelog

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

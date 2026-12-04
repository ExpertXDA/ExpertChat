# Music discs

[English](music-discs.en.md) | [Русский](music-discs.ru.md)

Enable `music-discs.enabled` in `plugins/ExpertChat/config.yml` and install ExpertBridge 4 on the server. Set `music-discs.ffmpeg` to an FFmpeg executable on the server and restart ExpertChat. `music-discs.radius` controls the audible radius in blocks. The module starts disabled. Regular Minecraft discs use vanilla playback.

Put an MP3, WAV, OGG or FLAC file in `plugins/ExpertChat/music/inbox/`. Import it with `/musicdisc import <track-id> <filename>`. Use `/musicdisc create <track-id> <artist> <title>` in game to make a disc from an imported track. Both commands require `expertchat.music.manage`. Import accepts files up to 48 MiB and stores tracks up to ten minutes, with a shared library quota.

Moderators can apply `MUSIC_MUTE` with `/expertchat mute <player> MUSIC_MUTE <duration> <reason>` to restrict creation of new discs. Playback of existing discs remains available according to its own permission.

Insert a custom disc in a jukebox. Use `/musicdisc player` while looking at the block, or sneak and interact with an empty hand. The panel displays the current title, artist, time and queue on a compatible Bridge client. A normal interaction ejects the disc. Use `expertchat.music.use` to insert a disc, pause, resume or eject it. You can also pause or resume by sneaking and interacting when the panel is unavailable.

With `expertchat.music.manage`, adjust the jukebox volume or add the disc held in either hand to its queue. A queue holds up to eight tracks and belongs to that jukebox session. Removing the inserted disc, breaking the block or unloading its chunk ends playback and clears the queue. Each listener uses their currently selected voice client.

After the chunk reloads, the disc stays in the jukebox. Sneak and interact with it to start the disc from the beginning with an empty queue.

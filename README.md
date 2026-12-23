# ExpertChat 2.0.0 Aurora

[English](README.md) | [Русский](README.ru.md)

ExpertChat adds local and global channels, direct messages, history, item cards and moderation to Minecraft 1.21.11. ExpertBridge enables a full messenger in the client. A call can include players using the Bridge client, Simple Voice Chat and Plasmo Voice.

## Install and build

1. Run Paper or Leaf **1.21.11** with **Java 21**. Copy `ExpertChat-2.0.0-aurora.7.jar` to `plugins/` and restart the server.
2. Run `/expertchat diagnostics`. The initial configuration uses SQLite. To use PostgreSQL, set `driver: postgresql` and configure the existing database in `storage.yml` before startup.
3. Install ExpertBridge 5.0.0 on the server and client for Aurora and the chat toolbar. Ordinary Minecraft clients can use chat and commands with the server plugin alone.

Build with `./gradlew build -PexpertBridgeApi=<path-to-api-jar>` or the Windows wrapper `gradlew.bat`. The build verifies the pinned SDK hash and writes the plugin JAR to `build/libs/`.

## Channels

The default local range is 100 blocks and 50 blocks in the Nether. Prefix a message with `!` to send that message to global chat. Use `\!` to keep a literal exclamation mark in the current channel. `/chat channel <id>` selects a channel for subsequent messages. `/chat settings mode toggle` always uses that selection.

| File | Settings |
| --- | --- |
| `config.yml` | Language, aliases, spam filters, cards and integrations |
| `channels.yml` | Permissions, ranges, cooldowns and attachment policies |
| `formats.yml` | MiniMessage and legacy colors, names and channel templates |
| `storage.yml` | Database connection, queue and retention |
| `calls.yml` | Voice provider, proximity, video grants and invitations |
| `media.yml` | HTTP upload, retention, quotas and sticker collections |

Use `SERVER`, `WORLD`, `RADIUS` or `PERMISSION` to choose channel recipients, or register a `CUSTOM` recipient provider through the [server API](docs/API.md). Send, read and history permissions are independent. Local history uses the saved recipients and current permissions. If another plugin owns `/msg` or `/reply`, use `/ecmsg` and `/ecreply` or change `aliases` in `config.yml`.

In the messenger, open `+` and choose **New channel** for an invite-only text feed or **New group chat** to pick several players. Group members can start or join the active call from the conversation header. Ordinary clients can use `/chat space` to create and manage these conversations and `/call chat <id>` to join the group call. Each join starts with call transmission disabled. Use the microphone button or `/call mic on` to allow transmission from your voice client. Server channels remain configured in `channels.yml`.

## In game

| Command | Action |
| --- | --- |
| `/expertchat`, `/ec`, `/chat` | Open chat. The Bridge messenger lists channels and direct conversations |
| `/chat local`, `/chat global`, `/chat channel <id>` | Select a channel |
| `/chat send <message>` | Send to the selected channel |
| `/chat history [channel] [search]` | Open or search channel history |
| `/chat history dm <player> [search]` | Open or search a direct conversation |
| `/ecmsg <player> <message>`, `/ecreply <message>` | Direct message or reply |
| `/ignore <player>` | Toggle ignore |
| `/showitem`, `/showinv`, `/showender` | Share an item card, inventory or ender chest when allowed |
| `/chat settings` | Channel mode, notifications, mentions and call invitations |
| `/call panel`, `/call` | Open the call panel or manage calls with commands |
| `/musicdisc player` | Open the player for a jukebox in reach |

## Administration

`/expertchat reload` applies compatible configuration changes. Restart for database credentials, HTTP bindings or command alias changes. `expertchat.admin` enables diagnostics, reload, announcements and visual chat clearing. `expertchat.moderate` enables restrictions, penalties and reports. The duration in `/expertchat mute <player> <restriction> <duration> <reason>` accepts values such as `5m`, `2h`, `7d` and `permanent`.

| Restriction | Scope |
| --- | --- |
| `MUTE`, `DM_MUTE` | Text and direct conversations |
| `IMAGE_MUTE`, `GIF_MUTE`, `VOICE_MUTE`, `STICKER_MUTE`, `MEDIA_MUTE` | Attachments and voice messages |
| `CARD_MUTE` | Item cards |
| `CALL_MUTE` | Calls |
| `PROXIMITY_MUTE` | Sending proximity voice through ExpertChat |
| `MUSIC_MUTE` | Creation of custom music discs |

Back up the ExpertChat database and configuration before upgrading. For rollback, stop the server and restore the compatible JAR and database snapshot together.

## Composer and media

ExpertBridge displays photos, GIFs, voice notes and shared items inside the Minecraft chat feed. The messenger previews photos and plays voice drafts before sending. Use the expression picker to browse emoji, GIFs and sticker packs. Configure the HTTPS endpoint in `media.yml` for file uploads and previews. Click a photo to open the full-size view, scroll to zoom, and press Esc to return. Both sides of a Bridge voice connection can use 48 kHz when supported.

ExpertChat settings include a local voice note volume slider from 0 to 100%. A fresh Bridge client uses Left Alt for Push-to-Talk. Change it in Minecraft Controls.

Set `aliases.exclusive-private: true` in `config.yml` to route explicit vanilla, CMI and Essentials private-message commands through ExpertChat.

Grant `expertchat.moderation.bypass` to exempt a player from blocked words, link and caps filters, spam, duplicate messages and slow mode. Channel permissions, mutes and message size limits still apply.

[All permissions and LuckPerms examples](docs/permissions.en.md).

## Integration guides

- [Calls and voice providers](docs/calls.en.md) and [music discs](docs/music-discs.en.md).
- [Media uploads and stickers](docs/media.md). HTTP upload starts disabled. Public access uses an HTTPS reverse proxy.
- [Messenger and Minecraft chat](docs/messenger.en.md) and [server API](docs/API.md).

# Messenger and Minecraft chat

[English](messenger.en.md) | [Русский](messenger.ru.md)

Use ExpertChat 1.1 with ExpertBridge 4 on the server and a matching client mod. The messenger requires UI schema 33. Select ExpertChat in the ordinary chat screen or run `/expertchat`. A compatible older Bridge UI can open the history window. Ordinary Minecraft clients use chat and commands.

## Send and find messages

- `[L]` identifies local messages and `[G]` identifies global messages. In the ordinary chat field, type `!hello` for one global message or `\!hello` to keep the punctuation in your selected channel. `/chat channel <id>` changes the persistent channel. Admins edit badges and templates in `formats.yml`.
- In the messenger, your messages use bubbles on the right and other players' messages appear on the left. Use the conversation list to switch channels and direct conversations. Search filters the selected history. A message menu offers actions based on your permissions.
- Choose **New conversation** to see the list of online players you can contact. Enter any part of a nickname to filter it, or leave the field empty to browse. Outside the messenger, `/ecmsg <name> <message>` and `/ecreply <message>` work without Bridge.
- Press **Enter** to send or **Shift+Enter** for a new line. Typing stays in the local draft until submission. A rejected message keeps its draft for editing.

## Attachments and calls

With [HTTP upload enabled](media.md), choose an image with the attachment control, paste it or drop the file onto that control. Review the preview, confirm the upload and send the draft. Attachment availability depends on the channel and permissions. An unprivileged viewer cannot open a read-only item or inventory card unless allowed to see the original message.

Use **Calls** or `/call panel` to open the [call panel](calls.en.md). Supported clients can watch video in the small overlay while switching back to chats or the game. Leaving the call ends playback for that player. Microphone controls live with the player's selected voice provider.

## Server integration

Minecraft chat keeps the Paper chat event and renderer path. On supported clients Bridge decorates signed messages using the original exact signature. The original message stays on the Minecraft path. Commands and the messenger use server messages, with Bridge notices when available and a normal chat fallback. Draft deduplication uses the player, session and request ID. The server rechecks conversation permissions on submission and the attachment grant on each authorized fetch.

See the [server API](API.md) for recipient and visibility providers.

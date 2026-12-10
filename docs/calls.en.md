# Calls

Call microphone transmission starts off on each join. Use the microphone button or `/call mic on` to allow transmission from your voice client, then use its push-to-talk or voice activation. `/call mic off` keeps incoming audio available. Members of a private group chat share one live call, opened from the conversation header or with `/call chat <id>`.

ExpertBridge 4.0.6 applies server visibility and spectator rules when delivering speech. Managed calls have no distance limit. If `pv-addon-spectator` is installed, Bridge suspends the add-on's spectator rebroadcast, which otherwise sends spectator voice to ordinary players.

[English](calls.en.md) | [Русский](calls.md)

## ExpertBridge 4

Install ExpertBridge 4 on Paper or Leaf 1.21.11 and leave `provider: auto` in `plugins/ExpertChat/calls.yml`. Bridge, Simple Voice Chat and Plasmo Voice clients can join the same call. The official SVC and Plasmo server plugins are optional when you enable Bridge's compatibility listeners. Players control their microphones and volume in their own voice client. The Bridge client asks for microphone access for the current connection.

Use the **Calls** button in the messenger or `/call panel` on a Bridge client to start a group, search for people to invite, or see the roster and active voice providers. `bridge-proximity` enables managed spatial voice as a separate feature. Participants leave that spatial channel while in a private call. `bridge-video` grants video access to compatible clients. The camera and screen picker is in the Bridge audio and video settings. A player authorizes capture on their own client.

Joining another group call while already in a call asks for confirmation. The current call stays connected until you confirm. Microphone transmission starts off in the new call. When using Bridge for voice, **Devices** in the call opens input and output selection, activation settings and a local level check.

### Native voice groups

With Bridge 4.1, the standard Simple Voice Chat **Group** menu lists an active call as `Call` followed by its short ID for authorized members and invitees. This uses Bridge's built-in Simple adapter. Servers running the official Simple server plugin continue using `/call accept` or the ExpertChat panel for private calls. The official group catalogue API cannot target a private entry to selected clients.

With `pv-addon-groups` installed, open **Calls → Plasmo voice groups**. The 2.x API lets ExpertChat list available rooms and join or leave through Plasmo. With 1.x, open the add-on's own `/groups browse` list from this screen. Plasmo handles room settings and permissions.

With a schema 34 Bridge client, select **Video** in your call to watch a shared camera or window. **Hide** closes the viewer and keeps the call connected. To start or stop sharing, use the Bridge audio and video settings.

In UI schema 35, closing the call panel or switching to **Chats** leaves the video playing in a small window. **Leave** and **End call** remove it. Use **Hide** while watching inside the call or close the overlay in **Audio and video**.

With a schema 36 client receiving voice through Bridge, the call roster shows activity and the local playback level beside each other participant. The meter responds to that player’s received voice. The slider changes your playback and works across Bridge calls and proximity voice. SVC and Plasmo listeners use their own client controls.

## Without ExpertBridge 4

In `auto` mode, ExpertChat can fall back to Simple Voice Chat. Install the SVC server plugin and make sure participants have a compatible client. Set `enable_groups=true` in `plugins/voicechat/voicechat-server.properties`, grant `voicechat.groups` and `expertchat.call`, and open the configured UDP port. The default SVC port is `24454/udp`. [Simple Voice Chat documentation](https://modrepo.de/minecraft/voicechat/wiki)

Participants join an isolated SVC group for the duration of the call. On exit, ExpertChat checks the previous group and current permissions. A player who switched to another group inside SVC keeps that selection.

## Commands

| Command | Action |
| --- | --- |
| `/call <player>`, `/call player <player>` | Call one player |
| `/call accept`, `/call decline` | Respond to an invitation |
| `/call cancel [player]` | Cancel an outgoing invitation |
| `/call group`, `/call invite <player>` | Start a group or invite someone |
| `/call leave`, `/call end` | Leave or end the call |
| `/call kick <player>`, `/call transfer <player>` | Remove a participant or transfer organizer rights |
| `/call status` | See the roster and elapsed time |
| `/call admin status`, `/call admin list` | Check voice integration or list active calls and their IDs |
| `/call admin join <player or ID>` | Join a call and notify its participants |
| `/call admin kick <player>` | Remove a participant |
| `/call admin end <player or ID>` | End a call |

Group management requires the organizer role. The admin commands require `expertchat.call.admin`. Use `/expertchat:call` if another plugin owns `/call`.

## Moderation and history

Local mute controls sending from the microphone and preserves listening. `/expertchat mute <player> CALL_MUTE <duration> <reason>` removes a player from managed calls and prevents them from joining again. `PROXIMITY_MUTE` blocks sending in ExpertChat proximity voice and preserves listening and call access. Use `/expertchat unmute` with the restriction name to revoke it. `full-mute-includes-calls` applies `MUTE` to calls.

`/ecignore <player>` hides that player's audio and video for you in a Bridge-managed call, and their voice in managed proximity chat. Other participants keep receiving the stream. Run the same command again to receive new frames from that player.

Use `CAMERA_MUTE`, `SCREENSHARE_MUTE` or `PRESENTATION_MUTE` with the same mute command to restrict camera, game/window/display sharing or other declared video sources separately. The participant keeps their call and can receive streams. Older clients without typed video grants temporarily lose publishing while any video restriction applies.

The history stores participants, times and invitation outcomes. Back up the database before upgrading. When rolling back to a build that predates the new 4.0 media restriction types, restore a compatible database snapshot.

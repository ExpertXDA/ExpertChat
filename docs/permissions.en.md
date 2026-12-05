# ExpertChat permissions

[Русский](permissions.ru.md)

**Everyone** includes all players by default. **OP** means server operators. **Nobody** means the permission is off by default, even for operators. Use LuckPerms to override these defaults.

| Permission | Default | Allows |
| --- | --- | --- |
| `expertchat.use` | Everyone | Chat, player commands and the messenger |
| `expertchat.dm` | Everyone | Direct messages |
| `expertchat.card.item` | Everyone | Share the item in your main hand with `/showitem` |
| `expertchat.card.inventory` | Everyone | Share an inventory snapshot with `/showinv` |
| `expertchat.card.ender` | OP | Share an ender chest snapshot with `/showender` |
| `expertchat.card.details` | OP | Include additional item details in shared cards |
| `expertchat.format` | OP | Use supported formatting tags in messages |
| `expertchat.media.upload` | Everyone | Upload media within the channel rules and `media.yml` settings |
| `expertchat.report` | Everyone | Report messages |
| `expertchat.pin` | OP | Pin and unpin messages in a channel |
| `expertchat.moderate` | OP | Manage mutes and reports, delete other players' messages, and moderate sticker packs |
| `expertchat.moderation.bypass` | Nobody | Bypass spam, repeated message, caps, word and link filters, and slow mode. Channel permissions, mutes and message length limits still apply |
| `expertchat.admin` | OP | Reload the configuration, send announcements, view diagnostics, manage channels and clear chat |
| `expertchat.spy.local` | OP | Enable local chat monitoring |
| `expertchat.spy.social` | OP | Enable direct message monitoring |
| `expertchat.call` | Everyone | Use voice and video calls when enabled in the configuration |
| `expertchat.call.admin` | OP | Use `/call admin` to list or join calls, remove participants, and end calls |
| `expertchat.music.use` | Everyone | Use custom music discs |
| `expertchat.music.manage` | OP | Import audio, create music discs and manage the queue |

## Channels

Grant send, read and history permissions separately. History also requires read permission.

| Channel | Send | Read | History | Default |
| --- | --- | --- | --- | --- |
| Local | `expertchat.channel.local.send` | `expertchat.channel.local.read` | `expertchat.channel.local.history` | Everyone |
| Global | `expertchat.channel.global.send` | `expertchat.channel.global.read` | `expertchat.channel.global.history` | Everyone |
| Trade | `expertchat.channel.trade.send` | `expertchat.channel.trade.read` | `expertchat.channel.trade.history` | Everyone |
| Staff | `expertchat.channel.staff.send` | `expertchat.channel.staff.read` | `expertchat.channel.staff.history` | OP |

For a custom channel, set the `send`, `read` and `history` keys under `channels.<id>.permissions` in `channels.yml`, then grant the corresponding nodes in LuckPerms. To restrict a sticker pack, set its `permission` field and grant that node to the players who may use it.

## LuckPerms

```text
/lp group moderator permission set expertchat.moderate true
/lp group moderator permission set expertchat.pin true
/lp group moderator permission set expertchat.channel.staff.send true
/lp group moderator permission set expertchat.channel.staff.read true
/lp group moderator permission set expertchat.channel.staff.history true
/lp group admin permission set expertchat.moderation.bypass true
/lp group default permission set expertchat.media.upload false
```

The last command disables media uploads for the `default` group. Grant moderation, administration and monitoring permissions separately. `expertchat.admin` has no child permissions.

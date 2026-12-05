# Права ExpertChat

[English](permissions.en.md)

«Все» означает, что право выдано обычным игрокам по умолчанию. «OP» означает, что по умолчанию оно выдано операторам. «Никому» означает, что право по умолчанию отключено даже для операторов. LuckPerms может переопределить любое из этих значений.

| Право | По умолчанию | Что открывает |
| --- | --- | --- |
| `expertchat.use` | Все | Чат, команды игрока и панель мессенджера |
| `expertchat.dm` | Все | Личные сообщения |
| `expertchat.card.item` | Все | Публикация предмета из руки через `/showitem` |
| `expertchat.card.inventory` | Все | Публикация снимка инвентаря через `/showinv` |
| `expertchat.card.ender` | OP | Публикация снимка эндер-сундука через `/showender` |
| `expertchat.card.details` | OP | Публикация расширенных сведений о предмете в карточке |
| `expertchat.format` | OP | Разрешённые теги форматирования в тексте игрока |
| `expertchat.media.upload` | Все | Загрузка медиа с учётом настроек канала и `media.yml` |
| `expertchat.report` | Все | Жалобы на сообщения |
| `expertchat.pin` | OP | Закрепление и открепление сообщений в канале |
| `expertchat.moderate` | OP | Муты, жалобы, удаление чужих сообщений и модерация стикеров |
| `expertchat.moderation.bypass` | Никому | Обход антиспама, повторов, капса, фильтров слов и ссылок и медленного режима. Права каналов, муты и лимит длины сообщения действуют |
| `expertchat.admin` | OP | Перезагрузка конфига, объявления, диагностика, управление каналами и очистка |
| `expertchat.spy.local` | OP | Режим наблюдения за локальным чатом |
| `expertchat.spy.social` | OP | Режим наблюдения за личными сообщениями |
| `expertchat.call` | Все | Обычные голосовые и видеозвонки, если они включены в конфиге |
| `expertchat.call.admin` | OP | `/call admin` со списком звонков, входом, исключением участника и завершением |
| `expertchat.music.use` | Все | Использование музыкальных пластинок |
| `expertchat.music.manage` | OP | Импорт аудио, создание пластинок и управление очередью |

## Каналы

Права записи, чтения и истории выдаются отдельно. Для доступа к истории также требуется право чтения.

| Канал | Отправка | Получение | История | По умолчанию |
| --- | --- | --- | --- | --- |
| Локальный | `expertchat.channel.local.send` | `expertchat.channel.local.read` | `expertchat.channel.local.history` | Все |
| Глобальный | `expertchat.channel.global.send` | `expertchat.channel.global.read` | `expertchat.channel.global.history` | Все |
| Торговля | `expertchat.channel.trade.send` | `expertchat.channel.trade.read` | `expertchat.channel.trade.history` | Все |
| Администрация | `expertchat.channel.staff.send` | `expertchat.channel.staff.read` | `expertchat.channel.staff.history` | OP |

Для своего канала задай права в `channels.yml` под `channels.<id>.permissions` с ключами `send`, `read` и `history`, затем выдай соответствующие узлы через LuckPerms. Ограничение отдельного набора стикеров берётся из поля `permission` этого набора. Его значение задаёт админ сервера.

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

Последняя команда отключает загрузку медиа для обычной группы. Выдай нужные права отдельно для модерации, администрирования и наблюдения. У `expertchat.admin` нет дочерних прав.

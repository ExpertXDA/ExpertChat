# ExpertChat 1.1.0-dev.1

[English](README.md) | [Русский](README.ru.md)

Серверный чат для Minecraft 1.21.11. Обычный клиент получает каналы, личные сообщения, историю, предметные карточки, настройки и модерацию. ExpertBridge добавляет панель в обычном чате и отдельный мессенджер. С ExpertBridge 4 в одном звонке могут участвовать игроки с клиентами Bridge, Simple Voice Chat и Plasmo Voice.

## Установка

1. Запусти Paper или Leaf **1.21.11** на **Java 21**. Результаты проверок по платформам и интеграциям описаны в [отчёте](docs/verification.md).
2. Положи `ExpertChat-1.1.0-dev.1.jar` в `plugins/` и перезапусти сервер. Для сборки из исходников используй `./gradlew build` или `gradlew.bat build` на Windows и передай `-PexpertBridgeApi=<путь-к-API-JAR>` или `-PexpertBridgeBundle=<путь-к-binary.zip>`. Сборка проверяет SHA-256 SDK ExpertBridge 4.0.0-dev.1. Результат будет в `build/libs/`.
3. Проверь `/expertchat diagnostics` и настройки в `plugins/ExpertChat/`. Плагин по умолчанию использует SQLite. Для PostgreSQL укажи `driver: postgresql` и параметры существующей базы в `storage.yml` до запуска.

Клиентский мод ExpertChat не требуется. Для полного мессенджера поставь ExpertBridge на сервер и клиент. Окно использует UI schema 33. Игроки с обычным клиентом продолжают общаться через штатный чат. Подключение голосовых клиентов и резервный режим без Bridge описаны в [руководстве по звонкам](docs/calls.md).

## Каналы и настройки

По умолчанию обычный текст идёт в локальный канал в радиусе 100 блоков, а в `world_nether` — 50. `!Всем привет` отправляет одну реплику в глобальный канал. `\!Это восклицание` сохраняет символ в тексте текущего канала. `/chat channel trade` выбирает торговый канал для следующих сообщений. `/chat settings mode toggle` оставляет маршрутизацию за постоянным выбором канала.

| Файл | Настройки |
|---|---|
| `config.yml` | Язык, алиасы, антиспам, фильтры, карточки и интеграции |
| `channels.yml` | Встроенные локальный и глобальный каналы, примеры `trade` и `staff`, права, области, радиусы, задержки и разрешённые вложения |
| `formats.yml` | MiniMessage, `&`-цвета, оформление ников, форматы каналов и переопределения по игроку, группе или разрешению |
| `storage.yml` | SQLite или PostgreSQL, очередь и срок хранения |
| `calls.yml` | Провайдер звонков, пространственный голос, доступ к видео, приглашения и серверный мут |
| `media.yml` | HTTP, сроки хранения вложений, размер, квоты и публикация пользовательских паков |

`/expertchat reload` применяет совместимые изменения. Для смены SQL-подключения, HTTP-настроек или регистрации алиасов перезапусти сервер. Если `/msg` или `/reply` уже использует другой плагин, ExpertChat по умолчанию сохраняет его регистрацию. Используй `/ecmsg` и `/ecreply` либо настрой `aliases` в `config.yml`.

Изменяй существующие каналы или добавляй свои в `channels.yml`. `SERVER` охватывает сервер, `WORLD` — текущий мир автора или заданный список миров, `RADIUS` ограничивает расстояние в мире автора, `PERMISSION` использует указанные разрешения. Провайдер получателей `CUSTOM` регистрируется через [API](docs/API.md). Игроки получают доступ к локальной истории по сохранённому списку получателей конкретного сообщения и текущим правам.

## Игровые команды

| Команда | Действие | Права |
|---|---|---|
| `/expertchat`, `/ec`, `/chat` | Меню. `/expertchat` открывает мессенджер на schema 33 или окно истории на совместимом старом Bridge | `expertchat.use` |
| `/chat local`, `/chat global`, `/chat toggle`, `/chat channel <id>` | Выбрать постоянный канал | `expertchat.use`, права чтения и отправки канала |
| `/chat send <текст>` | Отправить текст из команды | Права выбранного канала |
| `/chat history [канал] [поиск]`, `/chat history dm <игрок> [поиск]` | Смотреть и искать по истории. Ссылка внизу страницы открывает более ранние сообщения | Право истории канала или `expertchat.dm` |
| `/chat settings [параметр значение]` | Настроить режим каналов, уведомления, упоминания и приглашения | `expertchat.use`, отдельные права для spy |
| `/ecmsg <игрок> <текст>`, `/ecreply <текст>` | Личное сообщение игроку онлайн или ответ последнему собеседнику | `expertchat.dm` |
| `/ignore <игрок>`, `/ecignore <игрок>` | Включить или снять игнорирование | `expertchat.use` |
| `/showitem`, `/showinv`, `/showender` | Показать предмет в основной руке, снимок инвентаря или эндер-сундука | `expertchat.card.item`, `expertchat.card.inventory`, `expertchat.card.ender` соответственно |
| `/chat answer <uuid> <текст>`, `/chat react <uuid> <реакция>`, `/chat report <uuid> <причина>` | Ответ, реакция (`+1`, `-1`, `👍` и другие) или жалоба. UUID виден в подсказке `[·]` в истории | Доступ к сообщению и ограничения на соответствующее действие |
| `/chat edit <uuid> <текст>`, `/chat delete <uuid>`, `/chat pin <uuid>` | Правка текста, удаление, закрепление или открепление | Автор для правки. Автор или `expertchat.moderate` для удаления. `expertchat.pin` для закрепления в канале |
| `/chat stickers`, `/chat sticker <пак> <стикер> [--to <игрок>] [подпись]`, `/chat attachment <uuid> [--to <игрок>] [подпись]` | Каталог и отправка стикеров или уже загруженных вложений | `expertchat.media.upload` для отправки, права канала и пака |
| `/call` | Звонки и приглашения | `expertchat.call`. В резервном режиме SVC также нужно `voicechat.groups` |

Права канала задаются отдельно в `permissions.send`, `permissions.read` и `permissions.history`. Для цветного и декоративного форматирования игроку нужно `expertchat.format`. Для закрепления — `expertchat.pin`. Расширенные детали карточек доступны с `expertchat.card.details`. Просмотр эндер-сундуков дополнительно включается через `cards.ender-enabled`. Маркеры `[item]`, `[inv]`, `[ender]` можно настроить или заменить пустыми строками.

Параметры `mentions`, `notifications`, `calls`, `groupcalls`, `localspy` и `socialspy` принимают `on` или `off`. Например, `/chat settings calls off` отключает входящие звонки.

## Команды администрации

- С `expertchat.admin` доступны `/expertchat reload`, `/expertchat diagnostics`, `/expertchat channels`, `/expertchat announce <канал> <текст>`, `/expertchat clear`. Очистка добавляет отступ к видимому чату и оставляет историю в базе.
- С `expertchat.moderate` доступны `/expertchat mute <игрок> <ограничение> <срок> <причина>`, `/expertchat unmute <игрок> <ограничение>`, `/expertchat penalties <игрок>`, `/expertchat reports`, `/expertchat reportclose <uuid>` и `/expertchat stickers`. Для срока подходят `10s`, `5m`, `2h`, `7d`, `permanent`.
- Доступные ограничения — `MUTE`, `IMAGE_MUTE`, `GIF_MUTE`, `VOICE_MUTE`, `STICKER_MUTE`, `MEDIA_MUTE`, `DM_MUTE`, `CALL_MUTE`, `CARD_MUTE`, `PROXIMITY_MUTE`, `MUSIC_MUTE`.
- `expertchat.spy.local` и `expertchat.spy.social` открывают соответствующие режимы в `/chat settings`. Просмотры регистрируются в журнале. `expertchat.call.admin` открывает `/call admin`.

## Интеграции

- [Мультимедиа и стикеры](docs/media.md). HTTP по умолчанию выключен. Для доставки клиентам нужен HTTPS reverse proxy. В поставке есть серверный набор `expert`.
- [Голосовые провайдеры и команды звонков](docs/calls.md).
- [Серверный API](docs/API.md). LuckPerms предоставляет метаданные оформления, Vault Chat служит альтернативным источником. PlaceholderAPI применяется к доверенным шаблонам. Совместимость vanish использует `Player#canSee` и дополнительный провайдер видимости через API.
- [Интеграция интерфейса с ExpertBridge](docs/bridge-dev38.md) и [концепция интерфейса](docs/ui/CONCEPT.md).
- [Музыкальные пластинки](docs/music-discs.ru.md) · [Music discs](docs/music-discs.en.md).

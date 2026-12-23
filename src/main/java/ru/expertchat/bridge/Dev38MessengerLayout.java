package ru.expertchat.bridge;

import dev.expertbridge.api.ActionMenu;
import dev.expertbridge.api.MeasuredList;
import dev.expertbridge.api.MediaView;
import dev.expertbridge.api.UiCanvas;
import dev.expertbridge.api.UiDocument;
import dev.expertbridge.api.UiDraft;
import dev.expertbridge.api.UiGraphs;
import dev.expertbridge.api.UiHudPlacement;
import dev.expertbridge.api.UiItemGrid;
import dev.expertbridge.api.UiNodes;
import dev.expertbridge.api.UiPlayerPortrait;
import dev.expertbridge.api.UiPresentation;
import org.bukkit.entity.Player;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static dev.expertbridge.api.UiDocument.Kind.*;
import static ru.expertchat.bridge.Dev38Messenger.*;

final class Dev38MessengerLayout {
    private static final int WIDTH = 612;
    private static final int SIDEBAR = 152;
    private static final int THREAD = WIDTH - SIDEBAR - 4;
    private static final int ROW_HEIGHT = 32;
    private static final int FILTER_HEIGHT = 44;
    private static final int HUD_PREVIEW_WIDTH = 260;
    private static final int HUD_PREVIEW_HEIGHT = 105;
    private static final int HUD_HANDLE_HEIGHT = 19;
    static final Set<String> HISTORY_KINDS = Set.of("ANY", "TEXT", "IMAGE", "GIF", "VOICE", "FILE", "STICKER", "CARD");
    private static final String FLAT_WINDOW = "bridge.window/flat/1";
    private static final String BUBBLE_SIDES = "bridge.measured/bubbles/1:";
    private static final int MAX_FEED_HEIGHT = 115;
    private static final int DRAFT_HEIGHT = 20;
    // Keep the composer preview compact enough for the smallest supported
    // viewport; the native attachment control still exposes its full hitbox.
    private static final int ATTACHMENT_HEIGHT = 44;
    private static final int VOICE_HEIGHT = 60;
    private static final int STICKER_HEIGHT = 72;
    private static final int EXPRESSION_TABS_HEIGHT = 16;
    private static final int COLUMN_GAP = 4;
    private static final int TOOL_SIZE = 17;
    private static final int NAV_ROW_HEIGHT = 24;
    private static final int NAV_HEADER_HEIGHT = 52;
    private static final UiCanvas.Scene CHANNEL_ICON = new UiCanvas.Scene(List.of(
            iconLine("left", .43, .14, .29, .86), iconLine("right", .72, .14, .58, .86),
            iconLine("upper", .17, .39, .87, .39), iconLine("lower", .13, .64, .83, .64)));
    private static final UiCanvas.Scene DIRECT_ICON = new UiCanvas.Scene(List.of(
            new UiCanvas.Mark("message", UiCanvas.Shape.PATH, List.of(
                    new UiCanvas.Point(.22, .21), new UiCanvas.Point(.82, .21), new UiCanvas.Point(.82, .66),
                    new UiCanvas.Point(.44, .66), new UiCanvas.Point(.22, .83), new UiCanvas.Point(.22, .21)),
                    0, .08, AuroraTheme.SECONDARY, UiCanvas.Motion.STILL)));
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.systemDefault());
    private static final Set<String> TOGGLES = Set.of("reducedmotion", "gifautoplay", "mentions", "notifications", "calls",
            "groupcalls", "typing", "showtyping", "showimages", "glass", "blur",
            "compacthud", "callhud", "directnotices", "noticepreview", "donotdisturb", "privatemessages", "presence");
    private final Backend backend;

    private final java.util.function.Predicate<Player> viewportAvailable;
    private final java.util.function.Predicate<Player> portraitsAvailable;
    private final java.util.function.Predicate<Player> appearanceAvailable;
    private final java.util.function.Predicate<Player> scaleAvailable;

    Dev38MessengerLayout(Backend backend, java.util.function.Predicate<Player> viewportAvailable) {
        this(backend, viewportAvailable, player -> false, player -> false, player -> false);
    }

    Dev38MessengerLayout(Backend backend, java.util.function.Predicate<Player> viewportAvailable,
                         java.util.function.Predicate<Player> portraitsAvailable,
                         java.util.function.Predicate<Player> appearanceAvailable,
                         java.util.function.Predicate<Player> scaleAvailable) {
        this.backend = backend;
        this.viewportAvailable = viewportAvailable;
        this.portraitsAvailable = portraitsAvailable;
        this.appearanceAvailable = appearanceAvailable;
        this.scaleAvailable = scaleAvailable;
    }

    UiDocument messenger(Player player, Window view, List<Conversation> conversations, Conversation selected) {
        List<MeasuredList.Row> rows = view.rows.stream().map(row -> measuredRow(player, selected, view, row)).toList();
        boolean picker = (view.input != null || view.uploadKind == UploadKind.STICKER || expressionPicker(view))
                && view.edit == null && view.canStage();
        String status = status(player, view, selected);
        boolean reply = view.reply != null || view.edit != null;
        if (status.isEmpty() && reply) {
            status = view.edit != null ? word(player, "Редактирование сообщения", "Editing message")
                    : word(player, "Ответ на сообщение", "Replying to a message");
        }
        String callSummary = backend.callSummary(player);
        int callHeight = callSummary == null || callSummary.isBlank() ? 0 : 16;
        int composerHeight = picker && selected.writable() ? DRAFT_HEIGHT + 4 + pickerHeight(view) : DRAFT_HEIGHT;
        if (!view.draftMedia.isEmpty() && view.schema >= MeasuredList.MEDIA_COLLECTION_SCHEMA) composerHeight += draftMediaHeight(view, picker) + 4;
        int statusHeight = status.isEmpty() ? 0 : 24;
        int filterHeight = view.searchOpen && view.filtersOpen ? FILTER_HEIGHT : 0;
        int feedHeight = Math.clamp(172 - 34 - composerHeight - statusHeight - callHeight - filterHeight, 20, feedHeight(rows));
        int height = 34 + feedHeight + composerHeight + statusHeight + callHeight + filterHeight;
        boolean viewport = viewportAvailable.test(player);
        UiPresentation style = style(player);
        var root = UiNodes.node("root", COLUMN).size(WIDTH, height).text("ExpertChat")
                .tooltip(viewport ? UiDocument.VIEWPORT_WINDOW : FLAT_WINDOW).presentation(style);
        root.add(UiNodes.node("workspace", ROW).size(WIDTH, height).tooltip(viewport ? UiDocument.GROW : "")
                .add(sidebar(player, view, conversations, selected, height),
                        thread(player, view, selected, rows, feedHeight, status, reply, picker, viewport, callSummary, style)).build());
        return AuroraTheme.window(MESSENGER, viewport ? Math.min(view.schema, UiDocument.SCHEMA) : 33, root.build());
    }

    private static int feedHeight(List<MeasuredList.Row> rows) {
        if (rows.isEmpty()) return 20;
        if (rows.size() >= 4 || rows.stream().anyMatch(row -> row.media() != null)) {
            return MAX_FEED_HEIGHT;
        }
        int height = rows.stream().mapToInt(row -> {
            // Allow wrapping at the narrow end of the layout. The client measures exact glyph widths and scrolls any overflow.
            int lines = row.text().lines().mapToInt(line -> Math.max(1, Math.ceilDiv(line.codePointCount(0, line.length()), 26))).sum();
            return Math.max(ROW_HEIGHT, lines * 9 + 14);
        }).sum();
        return Math.min(height, MAX_FEED_HEIGHT);
    }

    private UiDocument.Node sidebar(Player player, Window view, List<Conversation> conversations, Conversation selected, int height) {
        boolean calls = backend.callsAvailable(player);
        var actions = UiNodes.node("sidebar-actions", CANVAS).size(calls ? 94 : 36, 16).canvas(new UiCanvas.Scene(List.of()))
                .add(tool("direct", 0, 0, "+", word(player, "Новый диалог", "New conversation")),
                        tool("settings", 19, 0, "⋯", word(player, "Настройки", "Settings")));
        if (calls) actions.add(UiNodes.node("calls", BUTTON).at(40, 0).size(53, 14)
                .text(word(player, "Звонки", "Calls")).action(action("calls")).build());
        var heading = UiNodes.node("sidebar-header", ROW).size(SIDEBAR, 16)
                .add(text("chat-list-title", word(player, "Чаты", "Chats"), 48, 10), actions.build());
        var sidebar = UiNodes.node("sidebar", COLUMN).size(SIDEBAR, height).insets(4, 4, 4, 4, 4)
                .add(heading.build(), UiNodes.node("sidebar-search", ROW).size(SIDEBAR - 8, 18)
                        .add(UiNodes.node("channel-search", SEARCH).size(SIDEBAR - 32, 18)
                                        .text(view.navSearch).tooltip(word(player, "Поиск чатов", "Find a chat"))
                                        .action(action("channel-search")).build(),
                                collectionButton("global-search", "⌕", 0, 0, 18, true)).build());
        String query = view.navSearch.toLowerCase(Locale.ROOT);
        var visible = conversations.stream().filter(entry -> entry.label().toLowerCase(Locale.ROOT).contains(query)
                || title(player, entry).toLowerCase(Locale.ROOT).contains(query)
                || entry.id().toLowerCase(Locale.ROOT).contains(query)).limit(192).toList();
        var pinnedOrder = backend.pinnedConversations(player);
        var visibleById = new java.util.HashMap<String, Conversation>();
        visible.forEach(entry -> visibleById.put(entry.id(), entry));
        var pinned = pinnedOrder.stream().map(visibleById::get).filter(java.util.Objects::nonNull).toList();
        var direct = visible.stream().filter(entry -> entry.direct() && !pinnedOrder.contains(entry.id())).toList();
        var channels = visible.stream().filter(entry -> !entry.direct() && !pinnedOrder.contains(entry.id())).toList();
        int width = SIDEBAR - 8;
        int navHeight = Math.max(24, height - NAV_HEADER_HEIGHT);
        var list = UiNodes.node("nav-scroll", SCROLL).size(width, navHeight);
        if (visible.isEmpty()) list.add(text("none", word(player, "Чаты не найдены", "No chats found"), width, 16));
        boolean portraits = portraitsAvailable.test(player);
        if (!pinned.isEmpty()) {
            list.add(text("pinned-chats", word(player, "Закреплённые", "Pinned conversations"), width, 12));
            addConversations(player, list, pinned, selected, width, portraits);
        }
        if (!channels.isEmpty()) {
            list.add(text("channel-chats", word(player, "Каналы", "Channels"), width, 12));
            addConversations(player, list, channels, selected, width, portraits);
        }
        if (!direct.isEmpty()) {
            list.add(text("direct-chats", word(player, "Личные", "Direct messages"), width, 12));
            addConversations(player, list, direct, selected, width, portraits);
        }
        return sidebar.add(list.build()).build();
    }

    private void addConversations(Player player, UiNodes.Builder list, List<Conversation> entries, Conversation selected,
                                  int width, boolean portraits) {
        for (Conversation entry : entries) {
            boolean active = entry.id().equals(selected.id());
            String key = "channel-" + scopeKey(entry.id());
            String name = title(player, entry);
            var card = UiNodes.node(key + "-card", PANEL).size(width, NAV_ROW_HEIGHT);
            if (portraits && entry.peer() != null && entry.label().matches("[A-Za-z0-9_]{1,16}")) {
                card.add(UiNodes.node(key + "-avatar", PLAYER_PORTRAIT).at(5, 4).size(16, 16)
                        .playerPortrait(new UiPlayerPortrait(entry.peer(), entry.label())).build());
            } else {
                card.add(UiNodes.node(key + "-icon", CANVAS).at(6, 5).size(14, 14)
                        .canvas(entry.direct() ? DIRECT_ICON : CHANNEL_ICON).build());
            }
            card.add(UiNodes.node(key, ROW).at(24, 0).size(width - 24, NAV_ROW_HEIGHT).text(name).tooltip(name)
                    .selected(active).action(action("channel"))
                    .add(label(key + "-label", name, 4, 7, width - 32, 10)).build());
            list.add(card.build());
        }
    }

    private UiDocument.Node thread(Player player, Window view, Conversation selected, List<MeasuredList.Row> rows,
                                   int feedHeight, String status, boolean reply, boolean picker, boolean viewport,
                                   String callSummary, UiPresentation style) {
        String title = title(player, selected);
        int callHeight = callSummary == null || callSummary.isBlank() ? 0 : 16;
        var pane = UiNodes.node("thread", COLUMN).size(THREAD, 172 + callHeight).tooltip(viewport ? UiDocument.GROW : "");
        if (callHeight != 0) {
            pane.add(UiNodes.node("active-call", BUTTON).size(THREAD, 14).text(callSummary)
                    .tooltip(word(player, "Открыть активный звонок", "Open active call"))
                    .action(action("calls")).build());
        }
        pane.add(UiNodes.node("thread-accent", CANVAS).size(THREAD, 2)
                        .canvas(AuroraTheme.accent(style)).build(), threadHeader(player, view, selected, viewport));
        if (view.searchOpen && view.filtersOpen) pane.add(historyFilters(player, view));
        var sides = new StringBuilder(BUBBLE_SIDES);
        var viewer = player.getUniqueId();
        for (Row row : view.rows) sides.append(viewer.equals(row.authorId()) ? '1' : '0');
        int rowHeight = switch (backend.preference(player, "density", "standard")) {
            case "compact" -> 26;
            case "comfortable" -> 44;
            default -> ROW_HEIGHT;
        };
        var textSize = backend.preference(player, "textsize", "standard");
        MeasuredList.TextLayout textLayout = view.schema >= MeasuredList.TEXT_LAYOUT_SCHEMA
                ? new MeasuredList.TextLayout(limit(view.search, 100), switch (textSize) {
                    case "small" -> 9;
                    case "large" -> 13;
                    default -> 9;
                }, switch (textSize) {
                    case "small" -> NAMESPACE + ":regular_small";
                    case "large" -> NAMESPACE + ":regular_large";
                    default -> "";
                }) : null;
        pane.add(UiNodes.node("history", MEASURED_LIST).size(THREAD, feedHeight).action(action("history")).text(title)
                .tooltip(sides.toString())
                .measuredList(new MeasuredList(view.generation, view.before, view.after, PAGE_SIZE, rowHeight, true, rows, textLayout)).build());
        if (!status.isEmpty()) {
            var statusRow = UiNodes.node("status-row", ROW).size(THREAD, 14)
                    .add(text("status", status, 170, 14));
            if (reply) statusRow.add(toolArea("reply-tools", tool("clear-reply", 0, 0, "×", word(player, "Отменить", "Cancel"))));
            pane.add(statusRow.build());
        }
        if (selected.writable()) pane.add(composer(player, view, picker, viewport));
        else pane.add(toolArea("readonly-tools", tool("refresh", 0, 0, "↻", word(player, "Обновить", "Refresh"))));
        return pane.build();
    }

    private UiDocument.Node threadHeader(Player player, Window view, Conversation selected, boolean viewport) {
        String call = view.searchOpen ? "" : backend.groupCallAction(player, selected.id());
        int infoWidth = view.searchOpen ? 105 : call.isEmpty() ? 190 : 126;
        var info = UiNodes.node("thread-info", COLUMN).size(infoWidth, 21).insets(0, 0, 0, 0, 2)
                .tooltip(viewport ? UiDocument.GROW : "")
                .add(text("thread-title", title(player, selected), infoWidth, 10),
                        text("thread-audience", audience(player, selected), infoWidth, 10));
        var header = UiNodes.node("thread-header", ROW).size(THREAD, 21).add(info.build());
        if (view.searchOpen) {
            header.add(search("search", view.search, 0, 0, 73, word(player, "Поиск по переписке", "Search messages")),
                    toolArea("history-filter-tools", tool("history-filters", 0, 0, view.historyFilter.active() ? "●" : "≡",
                            word(player, "Фильтры поиска", "Search filters"))),
                    toolArea("search-tools", tool("history-search", 0, 0, "×", word(player, "Закрыть поиск", "Close search"))));
        } else {
            if (!call.isEmpty()) header.add(UiNodes.node("conversation-call", BUTTON).size(70, 14)
                    .text(call).action(action("conversation-call")).build());
            if (selected.peer() != null || selected.id().startsWith("group_") || selected.id().startsWith("space_"))
                header.add(toolArea("profile-tools", tool("conversation-profile", 0, 0, "ⓘ",
                        word(player, "Информация о чате", "Conversation info"))));
            if (!selected.direct()) header.add(toolArea("pin-tools", tool("conversation-pins", 0, 0, "≡",
                    word(player, "Закреплённые сообщения", "Pinned messages"))));
            boolean pinned = backend.pinnedConversations(player).contains(selected.id());
            header.add(toolArea("conversation-pin-tools", tool("conversation-pin", 0, 0, pinned ? "★" : "☆", pinned
                    ? word(player, "Открепить диалог", "Unpin conversation") : word(player, "Закрепить диалог", "Pin conversation"))));
            header.add(toolArea("search-tools", tool("history-search", 0, 0, "⌕", word(player, "Поиск по переписке", "Search messages"))));
        }
        return header.build();
    }

    private UiDocument.Node historyFilters(Player player, Window view) {
        var kinds = List.of(option("ANY", word(player, "Любой тип", "Any type")), option("TEXT", word(player, "Текст", "Text")),
                option("IMAGE", word(player, "Фото", "Image")), option("GIF", "GIF"),
                option("VOICE", word(player, "Голосовые", "Voice")), option("FILE", word(player, "Файлы", "Files")),
                option("STICKER", word(player, "Стикеры", "Stickers")), option("CARD", word(player, "Карточки", "Cards")));
        var fields = UiNodes.node("history-filter-fields", ROW).size(THREAD, 18)
                .add(search("history-author", view.filterAuthor, 0, 0, 83, word(player, "Ник автора", "Author name")),
                        UiNodes.node("history-kind", DROPDOWN).size(107, 16)
                                .text(word(player, "Тип", "Type")).choices(kinds, view.filterKind.isEmpty() ? "ANY" : view.filterKind)
                                .action(action("history-kind")).build());
        var dates = UiNodes.node("history-filter-dates", ROW).size(THREAD, 18)
                .add(search("history-from", view.filterFrom, 0, 0, 61, word(player, "От · ГГГГ-ММ-ДД", "From · YYYY-MM-DD")),
                        search("history-until", view.filterUntil, 0, 0, 61, word(player, "До · ГГГГ-ММ-ДД", "Through · YYYY-MM-DD")),
                        collectionButton("history-apply", word(player, "Применить", "Apply"), 0, 0, 60, true),
                        collectionButton("history-reset", word(player, "Сброс", "Reset"), 0, 0, 39, true));
        return UiNodes.node("history-filter-panel", COLUMN).size(THREAD, FILTER_HEIGHT).add(fields.build(), dates.build()).build();
    }

    private UiDocument.Node composer(Player player, Window view, boolean picker, boolean viewport) {
        int maxText = Math.clamp(backend.maxDraftCodePoints(player), 1, 2047);
        boolean modernDraft = view.schema >= MeasuredList.MEDIA_COLLECTION_SCHEMA;
        boolean buttons = viewport && view.edit == null && view.canStage();
        boolean send = view.schema >= dev.expertbridge.api.ChatSurface.INLINE_SCHEMA;
        boolean files = view.schema >= MediaView.FILE_SCHEMA && backend.allowsAttachment(player, view.conversation, "FILE");
        int draftWidth = buttons ? THREAD - (view.schema >= 38 && !files ? 108 : 144)
                : !modernDraft && !picker && !view.draftMedia.isEmpty() ? THREAD - TOOL_SIZE - 4 : THREAD;
        if (send) draftWidth -= 25;
        var inputRow = UiNodes.node(picker || viewport ? "compose-input" : "composer", ROW).size(THREAD, DRAFT_HEIGHT)
                .add(UiNodes.node("draft", LOCAL_DRAFT).size(draftWidth, DRAFT_HEIGHT)
                        .text(word(player, "Сообщение…", "Message…"))
                        .tooltip(word(player, "Enter — отправить · Shift+Enter — новая строка",
                                "Enter to send · Shift+Enter for a new line"))
                        .action(action("submit"))
                        .draft(new UiDraft(scopeKey(view.conversation), Math.min(4094, maxText * 4), maxText, true,
                                view.reply == null ? "" : view.reply.toString(),
                                view.draftMedia.keySet().stream().map(UUID::toString).toList())).build());
        if (buttons && view.schema >= 38) {
            inputRow.add(attachmentButton(player, view, UploadKind.PHOTO, backend.allowsAttachment(player, view.conversation, "IMAGE")),
                    UiNodes.node("attach-expressions", BUTTON).size(32, DRAFT_HEIGHT)
                            .text(word(player, "Эмодзи, GIF и стикеры", "Emoji, GIFs and stickers"))
                            .tooltip("bridge.icon/1:expressions").buttonState(expressionPicker(view))
                            .action(action("attach-expressions")).build(),
                    attachmentButton(player, view, UploadKind.VOICE, backend.allowsAttachment(player, view.conversation, "VOICE")));
            if (files) inputRow.add(attachmentButton(player, view, UploadKind.FILE, true));
        } else if (buttons) {
            for (UploadKind kind : List.of(UploadKind.PHOTO, UploadKind.VOICE, UploadKind.GIF, UploadKind.STICKER))
                inputRow.add(attachmentButton(player, view, kind, backend.allowsAttachment(player, view.conversation, kind.content)));
        } else if (!modernDraft && !view.draftMedia.isEmpty()) {
            inputRow.add(toolArea("attachment-tools", tool("clear-attachment", 0, 0, "×", word(player, "Снять вложение", "Remove attachment"))));
        }
        if (send) inputRow.add(UiNodes.node("send-draft", BUTTON).size(22, DRAFT_HEIGHT)
                .text(word(player, "Отправить", "Send")).tooltip("bridge.icon/1:send:draft").action(action("submit")).build());
        boolean staged = modernDraft && !view.draftMedia.isEmpty();
        if (!picker && !staged) return inputRow.build();
        int height = DRAFT_HEIGHT + (picker ? 4 + pickerHeight(view) : 0) + (staged ? 4 + draftMediaHeight(view, picker) : 0);
        var container = UiNodes.node("composer", COLUMN).size(THREAD, height);
        if (staged) container.add(draftMedia(player, view, picker));
        if (picker && expressionPicker(view)) container.add(expressions(player, view));
        container.add(inputRow.build());
        if (picker && !expressionPicker(view)) container.add(view.uploadKind == UploadKind.STICKER ? stickers(player, view) : upload(player, view));
        return container.build();
    }

    private static int draftMediaHeight(Window view, boolean picker) { return view.draftPreview == null || picker ? 35 : 70; }

    private UiDocument.Node draftMedia(Player player, Window view, boolean picker) {
        var tray = UiNodes.node("draft-media", COLUMN).size(THREAD, draftMediaHeight(view, picker));
        var buttons = UiNodes.node("draft-media-options", ROW).size(THREAD, 14);
        int i = 0;
        for (var item : view.draftMedia.entrySet()) {
            String key = "draft-media-" + item.getKey();
            String label = draftMediaLabel(player, item.getValue());
            buttons.add(UiNodes.node(key, BUTTON).size(20, 14).text(Integer.toString(++i)).tooltip(label)
                    .buttonState(item.getKey().equals(view.draftSelected)).action(action(key)).build());
        }
        tray.add(buttons.build());
        var selected = view.draftMedia.get(view.draftSelected);
        if (selected != null) tray.add(UiNodes.node("draft-media-detail", ROW).size(THREAD, 16)
                .add(UiNodes.node("draft-media-label", TEXT).size(THREAD - 28, 14).text(draftMediaLabel(player, selected))
                                .tooltip(UiDocument.GROW).build(),
                        UiNodes.node("clear-attachment", BUTTON).size(22, 14).text("×")
                                .tooltip(word(player, "Убрать выбранное вложение", "Remove selected attachment"))
                                .action(action("clear-attachment")).build()).build());
        if (!picker && view.draftPreview != null) tray.add(UiNodes.node("draft-picture", MEDIA_VIEW).size(59, 31).media(view.draftPreview).build());
        return tray.build();
    }

    private static String draftMediaLabel(Player player, ru.expertchat.media.MediaAttachment attachment) {
        return switch (attachment.kind()) {
            case FILE -> limit(attachment.fileName(), 40);
            case IMAGE -> word(player, "Изображение", "Image");
            case GIF -> "GIF";
            case STICKER -> word(player, "Стикер", "Sticker");
            case VOICE -> word(player, "Голосовое сообщение", "Voice message");
        } + " · " + Math.max(1, Math.ceilDiv(attachment.size(), 1024)) + " KiB";
    }

    private static boolean expressionPicker(Window view) {
        return view.schema >= 38 && view.uploadKind != null && view.uploadKind.expressions();
    }

    private static int pickerHeight(Window view) {
        int height = switch (view.uploadKind == null ? UploadKind.PHOTO : view.uploadKind) {
            case STICKER -> STICKER_HEIGHT;
            case EMOJI -> 48;
            case VOICE -> VOICE_HEIGHT;
            default -> ATTACHMENT_HEIGHT;
        };
        return expressionPicker(view) ? height + EXPRESSION_TABS_HEIGHT + COLUMN_GAP : height;
    }

    private UiDocument.Node upload(Player player, Window view) {
        int height = view.uploadKind == UploadKind.VOICE ? VOICE_HEIGHT : ATTACHMENT_HEIGHT;
        if (view.input == null) return text("upload-status", word(player, "Подключаю загрузку…", "Preparing upload…"), THREAD, height);
        String label = switch (view.uploadKind == null ? UploadKind.PHOTO : view.uploadKind) {
            case VOICE -> word(player, "Голосовое сообщение", "Voice message");
            case FILE -> word(player, "Файл", "File");
            case GIF -> "GIF";
            default -> word(player, "Фото", "Photo");
        };
        return UiNodes.node("attach", ATTACHMENT_INPUT).size(THREAD, height)
                .text(label).action(action("attach")).attachment(view.input).build();
    }

    private UiDocument.Node expressions(Player player, Window view) {
        var tabs = UiNodes.node("expression-tabs", ROW).size(THREAD, EXPRESSION_TABS_HEIGHT);
        tabs.add(expressionTab("expression-emoji", word(player, "Эмодзи", "Emoji"), view.uploadKind == UploadKind.EMOJI, true),
                expressionTab("expression-gif", "GIF", view.uploadKind == UploadKind.GIF,
                        view.mediaAvailable && backend.allowsAttachment(player, view.conversation, "GIF")),
                expressionTab("expression-sticker", word(player, "Стикеры", "Stickers"), view.uploadKind == UploadKind.STICKER,
                        view.stickersAvailable && backend.allowsAttachment(player, view.conversation, "STICKER")));
        UiDocument.Node content = switch (view.uploadKind) {
            case GIF -> upload(player, view);
            case STICKER -> stickers(player, view);
            default -> emojis();
        };
        return UiNodes.node("expression-picker", COLUMN).size(THREAD, pickerHeight(view))
                .add(tabs.build(), content).build();
    }

    private static UiDocument.Node expressionTab(String key, String label, boolean selected, boolean enabled) {
        return UiNodes.node(key, BUTTON).size(76, EXPRESSION_TABS_HEIGHT).text(label).enabled(enabled).buttonState(selected).action(action(key)).build();
    }

    private static UiDocument.Node emojis() {
        var panel = UiNodes.node("emoji-grid", COLUMN).size(THREAD, 48);
        var entries = List.of("😀", "😂", "😉", "😍", "😎", "😮", "😢", "😡",
                "👍", "👎", "❤", "⭐", "🔥", "🎉", "✨", "👏");
        for (int row = 0; row < 2; row++) {
            var line = UiNodes.node("emoji-row-" + row, ROW).size(THREAD, 20);
            for (int index = row * 8; index < row * 8 + 8; index++) {
                line.add(UiNodes.node("emoji-" + index, BUTTON).size(32, 20).text(entries.get(index))
                        .tooltip("bridge.draft.insert/1:draft").action(action("emoji")).build());
            }
            panel.add(line.build());
        }
        return panel.build();
    }

    private UiDocument.Node stickers(Player player, Window view) {
        var catalog = view.stickerCatalog;
        var panel = UiNodes.node("sticker-picker", COLUMN).size(THREAD, STICKER_HEIGHT);
        if (catalog == null || catalog.packs().isEmpty()) {
            String label = view.inputPending ? word(player, "Загрузка стикеров…", "Loading stickers…")
                    : word(player, "Нет доступных стикеров", "No stickers available");
            return panel.add(text("sticker-status", label, THREAD, 14)).build();
        }
        var entries = UiNodes.node("sticker-list", SCROLL).size(THREAD, catalog.pages() > 1 ? 46 : STICKER_HEIGHT);
        boolean tiles = view.schema >= dev.expertbridge.api.ChatSurface.INLINE_SCHEMA;
        int line = 0;
        for (var pack : catalog.packs()) {
            if (tiles) entries.add(text("pack-" + line++, limit(pack.name(), 24), 150, 12));
            var cells = new ArrayList<UiDocument.Node>();
            for (var sticker : pack.stickers()) {
                String key = stickerKey(pack.id(), sticker.id());
                var preview = view.stickerPreviews.get(key);
                if (tiles) {
                    var cell = preview == null ? UiNodes.node(key, BUTTON).size(42, 36)
                            .text(limit(sticker.name(), 7))
                            : UiNodes.node(key, MEDIA_VIEW).size(42, 36).text(sticker.name())
                                    .media(preview).tooltip(dev.expertbridge.api.MediaView.PREVIEW_BUTTON);
                    cells.add(cell.enabled(!view.inputPending).action(action("sticker")).build());
                    if (cells.size() == 4) {
                        entries.add(UiNodes.node("sticker-grid-" + line++, ROW).size(180, 36)
                                .add(cells.toArray(UiDocument.Node[]::new)).build());
                        cells.clear();
                    }
                } else {
                    entries.add(UiNodes.node(key, BUTTON).size(158, 16).text(limit(sticker.name(), 26))
                            .tooltip(limit(pack.name() + " · " + sticker.name(), 80))
                            .enabled(!view.inputPending).action(action("sticker")).build());
                }
            }
            if (!cells.isEmpty()) entries.add(UiNodes.node("sticker-grid-" + line++, ROW).size(180, 36)
                    .add(cells.toArray(UiDocument.Node[]::new)).build());
        }
        panel.add(entries.build());
        if (catalog.pages() > 1) {
            var navigation = UiNodes.node("sticker-pages", ROW).size(THREAD, 14);
            navigation.add(UiNodes.node("sticker-prev", BUTTON).size(20, 14).text("‹")
                            .enabled(!view.inputPending && catalog.page() > 1).action(action("sticker-prev")).build(),
                    text("sticker-page", catalog.page() + "/" + catalog.pages(), 48, 14),
                    UiNodes.node("sticker-next", BUTTON).size(20, 14).text("›")
                            .enabled(!view.inputPending && catalog.page() < catalog.pages()).action(action("sticker-next")).build());
            panel.add(navigation.build());
        }
        return panel.build();
    }

    private UiDocument.Node attachmentButton(Player player, Window view, UploadKind kind, boolean permitted) {
        String key = "attach-" + kind.name().toLowerCase(Locale.ROOT);
        String label = switch (kind) {
            case PHOTO -> word(player, "Фото", "Photo");
            case VOICE -> word(player, "Записать голосовое", "Record voice note");
            case FILE -> word(player, "Прикрепить файл", "Attach a file");
            case GIF -> "GIF";
            case STICKER -> word(player, "Стикеры", "Stickers");
            case EMOJI -> word(player, "Эмодзи", "Emoji");
        };
        String hint = switch (kind) {
            case PHOTO -> "bridge.icon/1:photo";
            case VOICE -> "bridge.icon/1:microphone";
            case FILE -> "bridge.icon/1:file";
            default -> label;
        };
        boolean available = kind == UploadKind.STICKER ? view.stickersAvailable : view.mediaAvailable;
        return UiNodes.node(key, BUTTON).size(32, DRAFT_HEIGHT).text(label).tooltip(view.schema >= 38 ? hint : label)
                .enabled(available && permitted).buttonState(view.uploadKind == kind).action(action(key)).build();
    }

    private static UiDocument.Node toolArea(String key, UiDocument.Node button) {
        return UiNodes.node(key, CANVAS).size(TOOL_SIZE, 14).canvas(new UiCanvas.Scene(List.of())).add(button).build();
    }

    private static String title(Player player, Conversation conversation) {
        return switch (conversation.label()) {
            case "Локальный" -> word(player, "Локальный", "Local");
            case "Глобальный" -> word(player, "Глобальный", "Global");
            case "Торговля" -> word(player, "Торговля", "Trade");
            case "Администрация" -> word(player, "Администрация", "Staff");
            default -> limit(conversation.label(), 80);
        };
    }

    private static String audience(Player player, Conversation conversation) {
        if (conversation.direct()) return word(player, "Личная переписка", "Direct message");
        if (conversation.radius() >= 0) {
            String distance = conversation.radius() == Math.rint(conversation.radius())
                    ? Long.toString((long) conversation.radius()) : Double.toString(conversation.radius());
            return word(player, "Рядом · " + distance + " блоков", "Nearby · " + distance + " blocks");
        }
        if (!conversation.symbol().isEmpty()) return word(player, "Сервер · префикс ", "Server · prefix ") + conversation.symbol();
        return word(player, "Канал сервера", "Server channel");
    }

    private static UiCanvas.Mark iconLine(String key, double x1, double y1, double x2, double y2) {
        return new UiCanvas.Mark(key, UiCanvas.Shape.LINE, List.of(new UiCanvas.Point(x1, y1), new UiCanvas.Point(x2, y2)),
                0, .08, AuroraTheme.PRIMARY, UiCanvas.Motion.STILL);
    }

    private static UiDocument.Node panel(String key, int x, int y, int width, int height) {
        return UiNodes.node(key, CANVAS).at(x, y).size(width, height)
                .canvas(new UiCanvas.Scene(List.of())).build();
    }

    private static UiDocument.Node tool(String key, int x, int y, String glyph, String name) {
        return UiNodes.node(key, BUTTON).at(x, y).size(TOOL_SIZE, 14).text(glyph).tooltip(name).action(action(key)).build();
    }

    private static UiDocument.Node search(String key, String value, int x, int y, int width, String hint) {
        return UiNodes.node(key, SEARCH).at(x, y).size(width, 13).text(value).tooltip(hint).action(action(key)).build();
    }

    private String status(Player player, Window view, Conversation selected) {
        if (!view.status.isEmpty()) return limit(view.status, 160);
        String activity = backend.activityLabel(player, view.conversation);
        if (activity != null && !activity.isBlank()) return limit(activity, 160);
        if (!view.loaded) return word(player, "Загрузка истории…", "Loading history…");
        if (view.rows.isEmpty() && view.searching()) return word(player, "Ничего не найдено.", "No matching messages.");
        if (!selected.writable()) return word(player, "Только чтение", "Read only");
        if (view.rows.isEmpty()) return word(player, "Пока нет сообщений", "No messages yet");
        return "";
    }

    MeasuredList.Row measuredRow(Player player, Conversation conversation, Window view, Row row) {
        boolean showMedia = Boolean.parseBoolean(backend.preference(player, "showimages", "true"));
        StringBuilder body = new StringBuilder();
        if (row.pinned()) body.append(word(player, "Закреплено · ", "Pinned · "));
        String author = player.getUniqueId().equals(row.authorId()) ? word(player, "Ты", "You") : row.author();
        boolean today = row.created().atZone(ZoneId.systemDefault()).toLocalDate().equals(java.time.LocalDate.now());
        body.append(author).append("  ·  ").append((today ? TIME : DATE).format(row.created())).append('\n');
        if (row.replyId() != null) view.rows.stream().filter(other -> other.id().equals(row.replyId())).findFirst()
                .ifPresent(other -> body.append("↪ ").append(limit(other.author() + ": " + other.text(), 95)).append('\n'));
        body.append(row.text());
        if (row.reactions() != null && !row.reactions().isBlank()) body.append("  ").append(row.reactions());
        var media = row.attachments().stream().filter(item -> showMedia || !item.image()).map(item -> view.mediaRefs.get(item.id()))
                .filter(java.util.Objects::nonNull).limit(view.schema >= MeasuredList.MEDIA_COLLECTION_SCHEMA ? MeasuredList.MAX_ROW_MEDIA : 1).toList();
        return new MeasuredList.Row(row.id().toString(), row.version(), limit(body.toString(), 1024),
                menu(player, conversation, row), media.isEmpty() ? null : media.getFirst(),
                media.size() < 2 ? List.of() : media.subList(1, media.size()));
    }

    private ActionMenu menu(Player player, Conversation conversation, Row row) {
        var items = new ArrayList<ActionMenu.Item>();
        items.add(new ActionMenu.Item("copy", word(player, "Копировать", "Copy"), true, null));
        add(player, conversation, row, items, "reply", "Ответить", "Reply");
        add(player, conversation, row, items, "like", "Реакция 👍", "React 👍");
        add(player, conversation, row, items, "edit", "Редактировать", "Edit");
        add(player, conversation, row, items, "delete", "Удалить", "Delete");
        add(player, conversation, row, items, "pin", row.pinned() ? "Открепить" : "Закрепить", row.pinned() ? "Unpin" : "Pin");
        add(player, conversation, row, items, "report", "Пожаловаться", "Report");
        add(player, conversation, row, items, "profile", "Профиль автора", "Author profile");
        if (row.attachments().stream().anyMatch(Attachment::image))
            items.add(new ActionMenu.Item("gallery", word(player, "Открыть галерею", "Open gallery"), true, action("gallery")));
        else add(player, conversation, row, items, "card", "Открыть карточку", "View snapshot");
        return new ActionMenu(items);
    }

    UiDocument gallery(Player player, GalleryFrame frame, MediaView image) {
        int width = 252;
        var root = UiNodes.node("gallery-root", PANEL).size(width, 186).text(word(player, "Галерея", "Gallery"))
                .tooltip("bridge.window/flat/compact/1").presentation(style(player));
        if (image == null || (long) image.content().width() * image.content().height() > 8L * 1024 * 1024) {
            root.add(UiNodes.node("gallery-unavailable", TEXT).at(8, 65).size(width - 16, 13)
                    .text(word(player, "Изображение недоступно.", "Image unavailable.")).build());
        } else {
            root.add(UiNodes.node("gallery-image", MEDIA_VIEW).at(8, 2).size(width - 16, 148).media(image).build());
        }
        if (!frame.caption().isBlank()) root.add(UiNodes.node("gallery-caption", TEXT).at(8, 150).size(width - 16, 12)
                .text(limit(frame.caption().replace('\n', ' '), 55)).build());
        root.add(UiNodes.node("gallery-previous", BUTTON).at(8, 165).size(78, 16).text(word(player, "‹ Назад", "‹ Previous"))
                .enabled(frame.previous() != null).action(action("gallery-previous")).build(),
                UiNodes.node("gallery-next", BUTTON).at(width - 86, 165).size(78, 16).text(word(player, "Дальше ›", "Next ›"))
                        .enabled(frame.next() != null).action(action("gallery-next")).build());
        return AuroraTheme.window(GALLERY, image == null ? 33 : MediaView.PINNED_HTTPS_SCHEMA, root.build());
    }

    private void add(Player player, Conversation conversation, Row row, List<ActionMenu.Item> items,
                     String key, String ru, String en) {
        if (hasRowAction(player, conversation, row, key)) {
            items.add(new ActionMenu.Item(key, word(player, ru, en), true, action(key)));
        }
    }

    boolean hasRowAction(Player player, Conversation conversation, Row row, String item) {
        boolean own = player.getUniqueId().equals(row.authorId());
        return switch (item) {
            case "reply", "like" -> conversation.writable();
            case "edit" -> own && conversation.writable() && "TEXT".equalsIgnoreCase(row.kind());
            case "delete" -> own || player.hasPermission("expertchat.moderate");
            case "pin" -> player.hasPermission("expertchat.pin");
            case "report" -> !own && player.hasPermission("expertchat.report");
            case "profile" -> !own && row.authorId() != null;
            case "card" -> "CARD".equalsIgnoreCase(row.kind());
            case "gallery" -> row.attachments().stream().anyMatch(Attachment::image);
            default -> false;
        };
    }

    boolean isImage(Row row) {
        return Set.of("IMAGE", "GIF", "STICKER").stream().anyMatch(value -> value.equalsIgnoreCase(row.kind()));
    }

    UiDocument profile(Player player, PeerProfile profile, boolean hasReportContext) {
        var peer = profile.player();
        var root = UiNodes.node("profile-root", PANEL).size(245, 142).text(word(player, "Профиль", "Profile"))
                .tooltip(FLAT_WINDOW).presentation(style(player))
                .add(panel("profile-surface", 0, 0, 245, 142),
                        UiNodes.node("profile-avatar", PLAYER_PORTRAIT).at(8, 8).size(34, 34)
                                .playerPortrait(new UiPlayerPortrait(peer.id(), peer.name())).build(),
                        label("profile-name", limit(peer.name(), 30), 50, 8, 183, 11),
                        label("profile-status", profile.online() ? word(player, "В сети", "Online")
                                : word(player, "Статус недоступен", "Status unavailable"), 50, 21, 183, 10));
        if (!profile.title().isBlank()) root.add(label("profile-title", limit(profile.title(), 40), 50, 33, 183, 10));
        if (profile.operator()) root.add(label("profile-role", word(player, "Оператор сервера", "Server operator"), 50, 45, 183, 10));
        root.add(profileButton("profile-message", word(player, "Написать", "Message"), 8, 62, profile.writable()),
                profileButton("profile-call", word(player, "Позвонить", "Call"), 126, 62, profile.callable()),
                profileButton("profile-mute", profile.muted() ? word(player, "Вернуть уведомления", "Unmute alerts")
                        : word(player, "Заглушить уведомления", "Mute alerts"), 8, 84, true),
                profileButton("profile-block", word(player, "Заблокировать", "Block"), 126, 84, true));
        if (hasReportContext && player.hasPermission("expertchat.report")) root.add(profileButton("profile-report",
                word(player, "Жалоба на сообщение", "Report message"), 8, 106, true));
        return AuroraTheme.window(PROFILE, 33, root.build());
    }

    UiDocument groupProfile(Player player, GroupProfile group, int schema) {
        var root = UiNodes.node("group-profile-root", PANEL).size(245, 201)
                .text(word(player, "О группе", "Group info")).tooltip(FLAT_WINDOW).presentation(style(player))
                .add(panel("group-profile-surface", 0, 0, 245, 201),
                        UiNodes.node("group-avatar", PLAYER_PORTRAIT).at(8, 8).size(35, 35)
                                .playerPortrait(new UiPlayerPortrait(group.avatar().id(), group.avatar().name())).build(),
                        label("group-profile-name", limit(group.name(), 38), 50, 9, 187, 11),
                        label("group-owner", word(player, "Владелец · ", "Owner · ") + limit(group.owner().name(), 24), 50, 23, 187, 10),
                        label("group-member-count", word(player, "Участники · ", "Members · ") + group.members().size(), 8, 65, 229, 10),
                        profileButton("profile-mute", group.muted() ? word(player, "Вернуть уведомления", "Unmute alerts")
                                : word(player, "Заглушить уведомления", "Mute alerts"), 8, 162, true));
        if (group.managed()) root.add(profileButton("group-edit", word(player, "Изменить профиль", "Edit profile"), 126, 162, true));
        root.add(profileButton("group-manage", word(player, "Управление группой", "Manage group"), 8, 182, true));
        if (!group.description().isBlank()) root.add(UiNodes.node("group-description", TEXT).at(8, 45).size(229, 17)
                .text(group.description()).tooltip(group.description()).build());
        var people = UiNodes.node("group-members", SCROLL).size(229, 57);
        for (var member : group.members().stream().limit(60).toList()) {
            String key = "group-peer-" + member.id();
            String role = member.id().equals(group.owner().id()) ? word(player, " · владелец", " · owner")
                    : group.moderators().contains(member.id()) ? word(player, " · модератор", " · moderator") : "";
            var row = UiNodes.node(key, BUTTON).size(215, 15).text(limit(member.name() + role, 33))
                    .enabled(!member.id().equals(player.getUniqueId())).action(action("group-peer"));
            people.add(row.build());
        }
        root.add(positionedScroll("group-members-frame", 8, 77, 229, 57, people.build()),
                collectionButton("group-gallery", word(player, "Галерея", "Gallery"), 8, 139, 68, true),
                collectionButton("group-files", word(player, "Файлы", "Files"), 85, 139, 68, schema >= MediaView.FILE_SCHEMA),
                collectionButton("group-pins", word(player, "Закрепы", "Pins"), 162, 139, 75, true));
        return AuroraTheme.window(PROFILE, 33, root.build());
    }

    UiDocument manageGroup(Player player, Window view, GroupProfile group, List<DirectRecipient> candidates) {
        int width = 258;
        var root = UiNodes.node("group-manage-root", PANEL).size(width, 125)
                .text(word(player, "Управление группой", "Manage group")).tooltip(FLAT_WINDOW).presentation(style(player))
                .add(panel("group-manage-surface", 0, 0, width, 125));
        if (view.groupConfirmation != null) {
            String message = switch (view.groupConfirmation) {
                case TRANSFER -> word(player, "Передать владение группой?", "Transfer group ownership?");
                case DELETE -> word(player, "Удалить группу?", "Delete the group?");
                case KICK -> word(player, "Исключить выбранного участника?", "Remove the selected member?");
                default -> word(player, "Выйти из группы?", "Leave the group?");
            };
            root.add(label("group-confirm-question", message, 8, 22, 240, 16),
                    profileButton("group-manage-back", word(player, "Отмена", "Cancel"), 8, 96, true),
                    profileButton("group-manage-confirm", word(player, "Подтвердить", "Confirm"), 137, 96, true));
        } else {
            UUID actor = player.getUniqueId();
            var members = group.members().stream().filter(member -> !member.id().equals(actor)).limit(100).toList();
            if (group.canModerate(actor)) {
                root.add(manageChoice("group-manage-member", word(player, "Участник", "Member"), members, view.groupMember, 8),
                        manageChoice("group-manage-invitee", word(player, "Пригласить игрока", "Invite player"), candidates, view.groupInvite, 61));
                boolean member = members.stream().anyMatch(entry -> entry.id().equals(view.groupMember));
                boolean moderator = view.groupMember != null && group.moderators().contains(view.groupMember);
                boolean removable = member && !group.owner().id().equals(view.groupMember) && (group.managed() || !moderator);
                root.add(collectionButton("manage-kick", word(player, "Исключить", "Remove"), 8, 31, 69, removable),
                        collectionButton("manage-invite", word(player, "Пригласить", "Invite"), 175, 81, 75,
                                candidates.stream().anyMatch(candidate -> candidate.id().equals(view.groupInvite))));
                if (group.managed()) root.add(
                        collectionButton(moderator ? "manage-demote" : "manage-promote",
                                moderator ? word(player, "Снять роль", "Remove role") : word(player, "Модератор", "Make moderator"),
                                83, 31, 80, member),
                        collectionButton("manage-transfer", word(player, "Передать", "Transfer"), 169, 31, 81, member));
            }
            root.add(collectionButton("group-manage-back", word(player, "Назад", "Back"), 8, 104, 70, true),
                    collectionButton(group.managed() ? "manage-delete" : "manage-leave",
                            group.managed() ? word(player, "Удалить группу", "Delete group") : word(player, "Выйти из группы", "Leave group"),
                            137, 104, 113, true));
        }
        return AuroraTheme.window(PROFILE, 33, root.build());
    }

    private static UiDocument.Node manageChoice(String key, String label, List<DirectRecipient> people, UUID selected, int y) {
        var choices = new ArrayList<UiDocument.Option>();
        choices.add(option("none", "—"));
        for (var person : people) choices.add(option(person.id().toString(), limit(person.name(), 48)));
        String value = people.stream().anyMatch(person -> person.id().equals(selected)) ? selected.toString() : "none";
        return UiNodes.node(key, DROPDOWN).at(8, y).size(242, 17).text(label).action(action(key)).choices(choices, value).build();
    }

    UiDocument collection(Player player, Page page, boolean files, List<MediaView> attachments, boolean newer) {
        int width = 270;
        var list = UiNodes.node("collection-list", SCROLL).size(width - 16, 126);
        if (files) {
            for (var item : attachments) list.add(UiNodes.node("collection-file-" + item.content().id(), MEDIA_VIEW)
                    .size(width - 23, 30).media(item).build());
        } else {
            for (var row : page.rows()) {
                String title = row.author() + " · " + row.text().replace('\n', ' ');
                list.add(collectionButton("collection-jump-" + row.id(), limit(title, 59), 0, 0, width - 23, true));
            }
        }
        if (files ? attachments.isEmpty() : page.rows().isEmpty()) list.add(text("collection-empty",
                files ? word(player, "Нет доступных файлов", "No files available")
                        : word(player, "Нет закреплённых сообщений", "No pinned messages"), width - 23, 15));
        var root = UiNodes.node("collection-root", PANEL).size(width, 163).tooltip(FLAT_WINDOW).presentation(style(player))
                .text(files ? word(player, "Общие файлы", "Shared files") : word(player, "Закреплённые сообщения", "Pinned messages"))
                .add(panel("collection-surface", 0, 0, width, 163),
                        positionedScroll("collection-list-frame", 8, 8, width - 16, 126, list.build()),
                        collectionButton("collection-back", word(player, "Назад", "Back"), 8, 140, 48, true),
                        collectionButton("collection-refresh", "↻", 61, 140, 22, true),
                        collectionButton("collection-newer", word(player, "‹ Новее", "‹ Newer"), 100, 140, 74, newer),
                        collectionButton("collection-older", word(player, "Старше ›", "Older ›"), 183, 140, 79, !page.before().isEmpty()));
        return AuroraTheme.window(PROFILE, files ? MediaView.FILE_SCHEMA : 33, root.build());
    }

    UiDocument globalSearch(Player player, String query, List<Conversation> conversations, List<DirectRecipient> peers,
                            List<SearchHit> messages, boolean loading) {
        int width = 306;
        var results = UiNodes.node("global-results", SCROLL).size(width - 16, 127);
        if (!peers.isEmpty()) {
            results.add(text("global-players", word(player, "Игроки", "Players"), width - 22, 12));
            for (var peer : peers) results.add(collectionButton("global-peer-" + peer.id(), peer.name(), 0, 0, width - 22, true));
        }
        for (String category : List.of("direct", "group", "channel")) {
            var entries = conversations.stream().filter(entry -> category.equals(entry.direct() ? "direct"
                    : entry.id().startsWith("group_") ? "group" : "channel")).toList();
            if (entries.isEmpty()) continue;
            String label = switch (category) {
                case "direct" -> word(player, "Диалоги", "Direct messages");
                case "group" -> word(player, "Группы", "Groups");
                default -> word(player, "Каналы", "Channels");
            };
            results.add(text("global-" + category, label, width - 22, 12));
            for (var entry : entries) results.add(collectionButton("global-chat-" + scopeKey(entry.id()),
                    limit(entry.label(), 48), 0, 0, width - 22, true));
        }
        if (!messages.isEmpty()) {
            results.add(text("global-messages", word(player, "Сообщения", "Messages"), width - 22, 12));
            for (var hit : messages) {
                String excerpt = hit.conversation() + " · " + hit.message().author() + ": " + hit.message().text().replace('\n', ' ');
                results.add(collectionButton("global-message-" + hit.message().id(), limit(excerpt, 65), 0, 0, width - 22, true));
            }
        } else if (loading) results.add(text("global-searching", word(player, "Ищу сообщения…", "Searching messages…"), width - 22, 16));
        else if (query.isBlank()) results.add(text("global-prompt", word(player, "Ник, название или текст сообщения", "Player, chat name or message text"), width - 22, 16));
        else if (peers.isEmpty() && conversations.isEmpty())
            results.add(text("global-no-results", word(player, "Совпадений нет", "No matches"), width - 22, 16));
        return AuroraTheme.window(GLOBAL_SEARCH, 33, UiNodes.node("global-search-root", PANEL).size(width, 160)
                .text(word(player, "Поиск по ExpertChat", "Search ExpertChat")).tooltip(FLAT_WINDOW).presentation(style(player))
                .add(panel("global-surface", 0, 0, width, 160),
                        search("global-query", query, 8, 7, width - 16, word(player, "От 3 символов для поиска сообщений", "3 characters for message search")),
                        positionedScroll("global-results-frame", 8, 26, width - 16, 127, results.build())).build());
    }

    private static UiDocument.Node collectionButton(String key, String title, int x, int y, int width, boolean enabled) {
        return UiNodes.node(key, BUTTON).at(x, y).size(width, 16).text(title).enabled(enabled).action(action(key)).build();
    }

    private static UiDocument.Node positionedScroll(String key, int x, int y, int width, int height, UiDocument.Node scroll) {
        return UiNodes.node(key, PANEL).at(x, y).size(width, height).add(scroll).build();
    }

    UiDocument editGroupProfile(Player player, Window view, GroupProfile group) {
        var members = new ArrayList<UiDocument.Option>();
        members.add(option(group.avatar().id().toString(), group.avatar().name()));
        group.members().stream().filter(member -> !member.id().equals(group.avatar().id())).limit(46)
                .forEach(member -> members.add(option(member.id().toString(), member.name())));
        String avatar = view.groupAvatar.toString();
        return AuroraTheme.window(PROFILE, 33, UiNodes.node("group-edit-root", PANEL).size(245, 125)
                .text(word(player, "Профиль группы", "Group profile")).tooltip(FLAT_WINDOW).presentation(style(player))
                .add(panel("group-edit-surface", 0, 0, 245, 125),
                        label("group-edit-name-label", word(player, "Название", "Name"), 8, 7, 229, 10),
                        search("group-edit-name", view.groupLabel, 8, 19, 229, word(player, "До 48 символов", "Up to 48 characters")),
                        label("group-edit-description-label", word(player, "Описание", "Description"), 8, 36, 229, 10),
                        search("group-edit-description", view.groupDescription, 8, 48, 229, word(player, "До 140 символов", "Up to 140 characters")),
                        UiNodes.node("group-edit-avatar", DROPDOWN).at(8, 68).size(229, 17)
                                .text(word(player, "Аватар участника", "Member avatar")).action(action("group-edit-avatar"))
                                .choices(members, avatar).build(),
                        profileButton("group-edit-cancel", word(player, "Отмена", "Cancel"), 8, 101, true),
                        profileButton("group-edit-save", word(player, "Сохранить", "Save"), 126, 101, true)).build());
    }

    private static UiDocument.Node profileButton(String key, String title, int x, int y, boolean enabled) {
        return UiNodes.node(key, BUTTON).at(x, y).size(112, 17).text(title).enabled(enabled).action(action(key)).build();
    }

    enum SettingsTab {
        APPEARANCE("Внешний вид", "Appearance"), NOTIFICATIONS("Уведомления", "Notifications"),
        AUDIO("Аудио", "Audio"), PRIVACY("Приватность", "Privacy"),
        KEYBINDS("Горячие клавиши", "Key bindings"), PERFORMANCE("Производительность", "Performance");

        final String ru;
        final String en;

        SettingsTab(String ru, String en) {
            this.ru = ru;
            this.en = en;
        }

        String key() { return "settings-tab-" + name().toLowerCase(Locale.ROOT); }
    }

    UiDocument settings(Player player, Window view) {
        if (view.hudDraft != null) return hudEditor(player, view.hudDraft);
        int width = 340;
        int height = 163;
        var tab = view.settingsTab;
        var sidebar = UiNodes.node("settings-nav", PANEL).at(7, 9).size(99, height - 18);
        int tabY = 0;
        for (var item : SettingsTab.values()) {
            var button = UiNodes.node(item.key(), BUTTON).at(0, tabY).size(99, 18).text(word(player, item.ru, item.en))
                    .action(action(item.key()));
            if (view.schema >= dev.expertbridge.api.ChatSurface.INLINE_SCHEMA) button.buttonState(item == tab);
            sidebar.add(button.build());
            tabY += 21;
        }
        var body = UiNodes.node("settings-scroll", SCROLL).size(219, height - 31);
        boolean voiceVolume = view.schema >= dev.expertbridge.api.ChatSurface.INLINE_SCHEMA;
        if (tab == SettingsTab.APPEARANCE && scaleAvailable.test(player)) body.add(
                choice("uiscale", word(player, "Масштаб интерфейса", "Interface scale"), backend.preference(player, "uiscale", "100"),
                        List.of(option("80", "80%"), option("90", "90%"), option("100", "100%"), option("110", "110%"), option("120", "120%"))),
                clientSettings("hud-editor", word(player, "Редактор расположения HUD", "Edit HUD positions"), ""));
        switch (tab) {
            case APPEARANCE -> body.add(
                choice("theme", word(player, "Тема", "Theme"), backend.preference(player, "theme", "dark"),
                        List.of(option("dark", "Aurora Dark"), option("light", "Aurora Light"))),
                choice("accent", word(player, "Акцент", "Accent"), AuroraTheme.accentChoice(backend.preference(player, "accent", "#8DC7F1")),
                        List.of(option("blue", word(player, "Голубой", "Blue")), option("lilac", word(player, "Лиловый", "Lilac")),
                                option("pink", word(player, "Розовый", "Pink")))),
                search("customaccent", backend.preference(player, "accent", "#8DC7F1"), 0, 0, 211,
                        word(player, "Свой цвет #RRGGBB", "Custom color #RRGGBB")),
                toggle(player, "glass", "Стекло", "Glass", true),
                toggle(player, "blur", "Размытие фона", "Background blur", true),
                choice("shadowstrength", word(player, "Интенсивность тени", "Shadow intensity"), backend.preference(player, "shadowstrength", "45"),
                        List.of(option("20", "20%"), option("45", "45%"), option("70", "70%"))),
                choice("uiopacity", word(player, "Непрозрачность окна", "Window opacity"), backend.preference(player, "uiopacity", "91"),
                        List.of(option("70", "70%"), option("91", "91%"), option("100", "100%"))),
                choice("density", word(player, "Плотность сообщений", "Message density"), backend.preference(player, "density", "standard"),
                        List.of(option("compact", word(player, "Плотно", "Compact")),
                                option("standard", word(player, "Обычно", "Standard")),
                                option("comfortable", word(player, "Свободно", "Comfortable")))),
                choice("textsize", word(player, "Размер текста сообщений", "Message text size"), backend.preference(player, "textsize", "standard"),
                        List.of(option("small", word(player, "Мелкий", "Small")), option("standard", word(player, "Средний", "Standard")),
                                option("large", word(player, "Крупный", "Large")))),
                toggle(player, "reducedmotion", "Уменьшить движение", "Reduce motion", false),
                text("hud-heading", word(player, "Игровой интерфейс", "Game HUD"), 211, 11),
                toggle(player, "compacthud", "Компактный чат", "Compact chat", false),
                toggle(player, "callhud", "Индикатор звонка", "Call overlay", true),
                choice("hudopacity", word(player, "Непрозрачность HUD", "HUD opacity"), backend.preference(player, "hudopacity", "80"),
                        List.of(option("60", "60%"), option("80", "80%"), option("100", "100%"))));
            case NOTIFICATIONS -> body.add(
                toggle(player, "mentions", "Упоминания", "Mentions", true),
                toggle(player, "notifications", "Уведомления каналов", "Channel notifications", true),
                toggle(player, "directnotices", "Уведомления о личных сообщениях", "Direct-message notifications", true),
                toggle(player, "noticepreview", "Показывать текст в уведомлении", "Show message previews", true),
                toggle(player, "donotdisturb", "Не беспокоить", "Do not disturb", false),
                choice("noticetime", word(player, "Время уведомления", "Notification duration"), backend.preference(player, "noticetime", "5000"),
                        List.of(option("3000", "3 s"), option("5000", "5 s"), option("8000", "8 s"))),
                choice("noticevolume", word(player, "Громкость уведомлений", "Notification volume"), backend.preference(player, "noticevolume", "60"),
                        List.of(option("0", "0%"), option("30", "30%"), option("60", "60%"), option("100", "100%"))),
                toggle(player, "calls", "Входящие звонки", "Incoming calls", true),
                toggle(player, "groupcalls", "Групповые приглашения", "Group invitations", true));
            case AUDIO -> {
                if (voiceVolume) {
                    body.add(clientSettings("settings-audio", word(player, "Устройства и микрофон", "Devices and microphone"), "bridge.voice-devices/1"),
                            clientSettings("settings-levels", word(player, "Громкость звонков", "Call volume"), "bridge.voice-levels/1"),
                            UiNodes.node("voice-note-volume", SLIDER).size(211, 18)
                                    .text(word(player, "Громкость голосовых (%)", "Voice note volume (%)"))
                                    .tooltip(MediaView.VOICE_VOLUME).number(100, 0, 100, 1).build());
                }
            }
            case PRIVACY -> {
                body.add(toggle(player, "privatemessages", "Входящие личные сообщения", "Incoming direct messages", true),
                        toggle(player, "calls", "Входящие звонки", "Incoming calls", true),
                        toggle(player, "presence", "Показывать присутствие", "Show online status", true),
                        toggle(player, "typing", "Сообщать, что я печатаю", "Share typing activity", true),
                        text("blocked-heading", word(player, "Заблокированные игроки", "Blocked players"), 211, 11));
                var blocked = backend.blockedPlayers(player);
                int lastPage = Math.max(0, Math.ceilDiv(blocked.size(), 12) - 1);
                int page = Math.clamp(view.blockedPage, 0, lastPage);
                if (blocked.isEmpty()) body.add(text("blocked-empty", word(player, "Список пуст", "No blocked players"), 211, 16));
                for (var peer : blocked.subList(page * 12, Math.min(blocked.size(), (page + 1) * 12))) {
                    String key = "settings-unblock-" + peer.id();
                    body.add(UiNodes.node(key, BUTTON).size(211, 16)
                            .text(word(player, "Разблокировать ", "Unblock ") + limit(peer.name(), 28))
                            .action(action("settings-unblock")).build());
                }
                if (page > 0) body.add(clientSettings("settings-blocked-prev", word(player, "Предыдущая страница", "Previous page"), ""));
                if (page < lastPage) body.add(clientSettings("settings-blocked-next", word(player, "Следующая страница", "Next page"), ""));
            }
            case KEYBINDS -> body.add(clientSettings("settings-keybinds", word(player, "Настроить клавиши ExpertBridge", "Edit ExpertBridge key bindings"), "bridge.key-bindings/1"));
            case PERFORMANCE -> body.add(
                choice("quality", word(player, "Детализация стекла", "Glass quality"), backend.preference(player, "quality", "high"),
                        List.of(option("high", word(player, "С преломлением", "With refraction")),
                                option("balanced", word(player, "Только размытие", "Blur only")), option("low", word(player, "Матовый фон", "Solid")))),
                toggle(player, "showimages", "Показывать изображения", "Show images", true),
                toggle(player, "gifautoplay", "Автозапуск GIF", "Autoplay GIFs", false),
                toggle(player, "showtyping", "Показывать печатающих", "Show who is typing", true));
        }
        if (tab == SettingsTab.APPEARANCE && !scaleAvailable.test(player)) {
            var anchors = List.of(option("TOP_LEFT", word(player, "Сверху слева", "Top left")),
                    option("TOP_RIGHT", word(player, "Сверху справа", "Top right")),
                    option("BOTTOM_RIGHT", word(player, "Снизу справа", "Bottom right")));
            body.add(choice("hudanchor", word(player, "Положение чата", "Chat position"),
                            backend.preference(player, "hudanchor", "TOP_LEFT"), anchors),
                    choice("callhudanchor", word(player, "Положение звонка", "Call position"),
                            backend.preference(player, "callhudanchor", "TOP_RIGHT"), anchors));
        }
        var root = UiNodes.node("settings-root", PANEL).size(width, height)
                .text(word(player, "Настройки ExpertChat", "ExpertChat settings")).tooltip(FLAT_WINDOW).presentation(style(player))
                .add(panel("settings-surface", 0, 0, width, height), sidebar.build(),
                        label("settings-section", word(player, tab.ru, tab.en), 113, 8, 216, 12),
                        positionedScroll("settings-scroll-frame", 113, 24, 219, height - 31, body.build())).build();
        return AuroraTheme.window(SETTINGS, voiceVolume ? dev.expertbridge.api.ChatSurface.INLINE_SCHEMA : 33, root);
    }

    private UiDocument hudEditor(Player player, AuroraHudLayout preview) {
        int width = HUD_PREVIEW_WIDTH + 16;
        var graph = UiNodes.node("hud-move", GRAPH).at(8, 24).size(HUD_PREVIEW_WIDTH, HUD_PREVIEW_HEIGHT)
                .action(action("hud-move")).graph(List.of(), true)
                .add(hudHandle("hud-chat", word(player, "Компактный чат", "Compact chat"), preview.chat()),
                        hudHandle("hud-call", word(player, "Звонок", "Call"), preview.call()));
        var root = UiNodes.node("hud-editor-root", PANEL).size(width, 158).text(word(player, "Расположение HUD", "HUD positions"))
                .tooltip(FLAT_WINDOW).presentation(style(player))
                .add(panel("hud-editor-surface", 0, 0, width, 158),
                        label("hud-editor-instruction", word(player, "Перетащи панели на схеме экрана", "Drag the panels on the screen preview"), 8, 7, width - 16, 11),
                        graph.build(),
                        collectionButton("hud-cancel", word(player, "Отмена", "Cancel"), 8, 136, 73, true),
                        collectionButton("hud-reset", word(player, "Сброс", "Reset"), 91, 136, 73, true),
                        collectionButton("hud-save", word(player, "Сохранить", "Save"), 177, 136, 91, true)).build();
        return AuroraTheme.window(SETTINGS, UiHudPlacement.POSITION_SCHEMA, root);
    }

    private static UiDocument.Node hudHandle(String key, String name, AuroraHudLayout.Point point) {
        int width = hudHandleWidth(key);
        int x = Math.round(point.x() * (HUD_PREVIEW_WIDTH - width) / 100f);
        int y = Math.round(point.y() * (HUD_PREVIEW_HEIGHT - HUD_HANDLE_HEIGHT) / 100f);
        return UiNodes.node(key, BUTTON).at(x, y).size(width, HUD_HANDLE_HEIGHT).text(name).action(action(key)).build();
    }

    AuroraHudLayout.Point hudPoint(UiGraphs.Move move) {
        int x = Math.round(100f * move.x() / (HUD_PREVIEW_WIDTH - hudHandleWidth(move.key())));
        int y = Math.round(100f * move.y() / (HUD_PREVIEW_HEIGHT - HUD_HANDLE_HEIGHT));
        return new AuroraHudLayout.Point(Math.clamp(x, 0, 100), Math.clamp(y, 0, 100));
    }

    private static int hudHandleWidth(String key) { return key.equals("hud-chat") ? 104 : 75; }

    private static UiDocument.Node clientSettings(String key, String label, String control) {
        return UiNodes.node(key, BUTTON).size(211, 18).text(label).tooltip(control).action(action(key)).build();
    }

    boolean validPreference(String key, String value) {
        if (TOGGLES.contains(key)) return value.equals("false") || value.equals("true");
        return switch (key) {
            case "theme" -> value.equals("dark") || value.equals("light");
            case "quality" -> Set.of("high", "balanced", "low").contains(value);
            case "accent" -> Set.of("blue", "lilac", "pink").contains(value);
            case "customaccent" -> value.matches("#[0-9a-fA-F]{6}");
            case "shadowstrength" -> Set.of("20", "45", "70").contains(value);
            case "uiopacity" -> Set.of("70", "91", "100").contains(value);
            case "uiscale" -> Set.of("80", "90", "100", "110", "120").contains(value);
            case "density" -> Set.of("compact", "standard", "comfortable").contains(value);
            case "textsize" -> Set.of("small", "standard", "large").contains(value);
            case "noticevolume" -> Set.of("0", "30", "60", "100").contains(value);
            case "hudanchor", "callhudanchor" -> Set.of("TOP_LEFT", "TOP_RIGHT", "BOTTOM_RIGHT").contains(value);
            case "hudopacity" -> Set.of("60", "80", "100").contains(value);
            case "noticetime" -> Set.of("3000", "5000", "8000").contains(value);
            default -> false;
        };
    }

    String preferenceValue(String key, String value) {
        return key.equals("accent") ? AuroraTheme.accentPreference(value) : value;
    }

    UiDocument direct(Player player, Window view, List<DirectRecipient> players) {
        int width = 228;
        int pageSize = 48;
        String query = view.directName.toLowerCase(Locale.ROOT);
        var matches = players.stream().filter(peer -> peer.name().toLowerCase(Locale.ROOT).contains(query))
                .sorted(Comparator.comparing((DirectRecipient peer) -> !peer.name().toLowerCase(Locale.ROOT).startsWith(query))
                        .thenComparing(DirectRecipient::name, String.CASE_INSENSITIVE_ORDER).thenComparing(DirectRecipient::id)).toList();
        int pages = Math.max(1, Math.ceilDiv(matches.size(), pageSize));
        int page = Math.clamp(view.directPage, 0, pages - 1);
        var visible = matches.subList(page * pageSize, Math.min(matches.size(), (page + 1) * pageSize));
        int listHeight = Math.clamp(visible.size() * 18 - 4, 17, 103);
        int footer = 45 + listHeight;
        int height = footer + 39;
        var root = UiNodes.node("root", PANEL).size(width, height)
                .text(view.pickingGroup ? word(player, "Участники группы", "Group members")
                        : word(player, "Новый диалог", "New conversation")).tooltip(FLAT_WINDOW).presentation(style(player))
                .add(panel("direct-surface", 0, 0, width, height),
                        tool("direct-back", 7, 5, "‹", word(player, "Назад к чатам", "Back to conversations")),
                        label("direct-title", word(player, "Игроки онлайн", "Players online"), 30, 8, 98, 10),
                        search("direct-name", view.directName, 7, 24, 214, word(player, "Введи часть ника", "Enter any part of a name")));
        if (!view.pickingGroup) root.add(UiNodes.node("new-channel", BUTTON).at(133, 5).size(88, 14)
                .text(word(player, "Новый канал", "New channel")).action(action("new-channel")).build());
        var list = UiNodes.node("direct-list", SCROLL).at(7, 42).size(214, listHeight);
        if (visible.isEmpty()) list.add(text("direct-empty", word(player, "Игроки не найдены", "No players found"), 214, 17));
        for (DirectRecipient peer : visible) {
            String key = "direct-player-" + peer.id();
            boolean included = view.pickingGroup && view.groupInvitees.contains(peer.id());
            String name = included ? "✓ " + peer.name() : peer.name();
            list.add(UiNodes.node(key, ROW).size(214, 14).text(name).selected(included).action(action("direct-player"))
                    .add(label(key + "-label", name, 1, 3, 206, 10)).build());
        }
        root.add(list.build());
        if (!view.directStatus.isEmpty()) root.add(label("direct-status", view.directStatus, 7, footer, 214, 17));
        else if (pages > 1) root.add(label("direct-count", (page + 1) + " / " + pages, 7, footer + 3, 96, 10));
        if (page > 0) root.add(tool("direct-prev", 184, footer, "‹", word(player, "Назад по списку", "Previous players")));
        if (page + 1 < pages) root.add(tool("direct-next", 204, footer, "›", word(player, "Дальше по списку", "Next players")));
        root.add(UiNodes.node("new-group", BUTTON).at(7, footer + 19).size(145, 14)
                .text(view.pickingGroup ? word(player, "Далее · ", "Next · ") + view.groupInvitees.size()
                        : word(player, "Новый групповой чат", "New group chat"))
                .enabled(!view.pickingGroup || !view.groupInvitees.isEmpty()).action(action("new-group")).build());
        return AuroraTheme.window(MESSENGER, 33, root.build());
    }

    UiDocument createChannel(Player player, Window view) {
        int width = 228;
        int height = 88;
        String heading = view.pickingGroup ? word(player, "Новый групповой чат", "New group chat")
                : word(player, "Новый канал", "New channel");
        return AuroraTheme.window(MESSENGER, 33, UiNodes.node("root", PANEL).size(width, height)
                .text(heading).tooltip(FLAT_WINDOW).presentation(style(player))
                .add(panel("new-channel-surface", 0, 0, width, height),
                        search("new-channel-name", view.channelName, 7, 7, 214, word(player, "Название", "Name")),
                        label("new-channel-access", word(player, "Вход по приглашению", "Invitation only"), 7, 28, 214, 10),
                        UiNodes.node("new-channel-back", BUTTON).at(7, 45).size(61, 16)
                                .text(word(player, "Назад", "Back")).enabled(!view.channelPending).action(action("new-channel-back")).build(),
                        UiNodes.node("new-channel-submit", BUTTON).at(127, 45).size(94, 16)
                                .text(word(player, "Создать", "Create")).enabled(!view.channelPending)
                                .action(action("new-channel-submit")).build(),
                        label("new-channel-status", view.channelPending ? word(player, "Создаём канал…", "Creating channel…")
                                : view.channelStatus, 7, 68, 214, 12)).build());
    }

    UiDocument card(Player player, List<String> slots, boolean nativeGrid) {
        List<String> visible = slots.stream().limit(54).map(value -> value == null || value.length() > 4096 ? "" : value).toList();
        int columns = Math.min(9, visible.size());
        var grid = new UiItemGrid(columns, visible);
        int width = Math.max(176, columns * 18);
        int height = grid.rows() * 18;
        var root = UiNodes.node("root", PANEL).size(width, height + 10)
                .text(word(player, "ExpertChat · Снимок", "ExpertChat · Snapshot")).tooltip(FLAT_WINDOW).presentation(style(player));
        if (nativeGrid) {
            root.add(UiNodes.node("items", ITEM_GRID).size(width, height).itemGrid(grid).build());
        } else {
            root.add(iconGrid(grid, width, height));
        }
        return AuroraTheme.window(Dev38Messenger.CARD, 33, root.build());
    }

    private static UiDocument.Node iconGrid(UiItemGrid grid, int width, int height) {
        var frame = UiNodes.node("items", PANEL).size(width, height);
        var outlines = new ArrayList<UiCanvas.Mark>();
        var icons = new ArrayList<UiDocument.Node>();
        int inset = (width - grid.columns() * 18) / 2;
        for (int index = 0; index < grid.slots().size(); index++) {
            int x = inset + index % grid.columns() * 18;
            int y = index / grid.columns() * 18;
            double left = (double) x / width;
            double top = (double) y / height;
            double right = (double) (x + 17) / width;
            double bottom = (double) (y + 17) / height;
            outlines.add(new UiCanvas.Mark("slot-" + index, UiCanvas.Shape.PATH,
                    List.of(new UiCanvas.Point(left, top), new UiCanvas.Point(right, top), new UiCanvas.Point(right, bottom),
                            new UiCanvas.Point(left, bottom), new UiCanvas.Point(left, top)),
                    0, 0.006, 0xAA8887AD, UiCanvas.Motion.STILL));
            String item = grid.slots().get(index);
            if (!item.isEmpty()) {
                icons.add(UiNodes.node("item-" + index, ICON).at(x + 1, y + 1).size(16, 16).text(item).build());
            }
        }
        return frame.add(UiNodes.node("slot-outlines", CANVAS).size(width, height).canvas(new UiCanvas.Scene(outlines)).build())
                .add(icons.toArray(UiDocument.Node[]::new)).build();
    }

    UiPresentation style(Player player) {
        var style = AuroraTheme.presentation(player, backend, appearanceAvailable.test(player));
        return scaleAvailable.test(player) ? AuroraTheme.scale(style, backend.preference(player, "uiscale", "100")) : style;
    }

    private UiDocument.Node toggle(Player player, String key, String ru, String en, boolean initial) {
        return choice(key, word(player, ru, en), backend.preference(player, key, Boolean.toString(initial)),
                List.of(option("true", word(player, "Вкл.", "On")), option("false", word(player, "Выкл.", "Off"))));
    }

    private static UiDocument.Node choice(String key, String title, String selected, List<UiDocument.Option> options) {
        String valid = options.stream().filter(entry -> entry.value().equalsIgnoreCase(selected)).findFirst()
                .orElse(options.getFirst()).value();
        return UiNodes.node(key, DROPDOWN).size(211, 16).text(title).action(action(key)).choices(options, valid).build();
    }

    private static UiDocument.Option option(String id, String label) { return new UiDocument.Option(id, label, true); }

    private static UiDocument.Node label(String key, String title, int x, int y, int width, int height) {
        return UiNodes.node(key, TEXT).at(x, y).size(width, height).text(title).build();
    }

    private static UiDocument.Node text(String key, String content, int width, int height) {
        return UiNodes.node(key, TEXT).size(width, height).text(content).build();
    }

    static String limit(String value, int maxLength) {
        if (value.length() <= maxLength) return value;
        int end = maxLength - 1;
        if (Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end) + "…";
    }
}

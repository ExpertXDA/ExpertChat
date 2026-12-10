package ru.expertchat.bridge;

import dev.expertbridge.api.ActionMenu;
import dev.expertbridge.api.GlassMaterial;
import dev.expertbridge.api.MeasuredList;
import dev.expertbridge.api.UiCanvas;
import dev.expertbridge.api.UiDocument;
import dev.expertbridge.api.UiDraft;
import dev.expertbridge.api.UiItemGrid;
import dev.expertbridge.api.UiNodes;
import dev.expertbridge.api.UiPresentation;
import dev.expertbridge.api.UiTransition;
import org.bukkit.entity.Player;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static dev.expertbridge.api.UiDocument.Kind.*;
import static ru.expertchat.bridge.Dev38Messenger.*;

final class Dev38MessengerLayout {
    private static final int WIDTH = 612;
    private static final int SIDEBAR = 152;
    private static final int THREAD = WIDTH - SIDEBAR - 4;
    private static final int ROW_HEIGHT = 32;
    private static final String FLAT_WINDOW = "bridge.window/flat/1";
    private static final String BUBBLE_SIDES = "bridge.measured/bubbles/1:";
    private static final int MAX_FEED_HEIGHT = 115;
    private static final int DRAFT_HEIGHT = 20;
    // Keep the composer preview compact enough for the smallest supported
    // viewport; the native attachment control still exposes its full hitbox.
    private static final int ATTACHMENT_HEIGHT = 44;
    private static final int STICKER_HEIGHT = 72;
    private static final int EXPRESSION_TABS_HEIGHT = 16;
    private static final int COLUMN_GAP = 4;
    private static final int TOOL_SIZE = 17;
    private static final int LOCAL = 0xFF82E6C7;
    private static final int GLOBAL = 0xFFC9B5FF;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.systemDefault());
    private static final Set<String> TOGGLES = Set.of("reducedmotion", "gifautoplay", "mentions", "notifications", "calls",
            "groupcalls", "typing", "showtyping", "showimages", "glass", "blur");
    private static final UiPresentation.Theme DARK = new UiPresentation.Theme(0xF817202C, 0xFF1E2D3C, 0xFF2A3D50,
            0xFF435B70, 0xFFF2F6FF, 0xFFABBDCD, 0xFF62DCC9, GLOBAL, 0xFFE4DBFF, 0xFFFFA8AA, LOCAL);
    private static final UiPresentation.Theme LIGHT = new UiPresentation.Theme(0xECF1F1FA, 0xFFE4E7F5, 0xFFD8DDF1,
            0xFF727A9B, 0xFF161827, 0xFF4F5671, 0xFF005D78, 0xFF554088, 0xFF45316B, 0xFF982C37, 0xFF24694B);

    private final Backend backend;

    private final java.util.function.Predicate<Player> viewportAvailable;

    Dev38MessengerLayout(Backend backend, java.util.function.Predicate<Player> viewportAvailable) {
        this.backend = backend;
        this.viewportAvailable = viewportAvailable;
    }

    UiDocument messenger(Player player, Window view, List<Conversation> conversations, Conversation selected) {
        List<MeasuredList.Row> rows = view.rows.stream().map(row -> measuredRow(player, selected, view, row)).toList();
        boolean picker = (view.input != null || view.uploadKind == UploadKind.STICKER || expressionPicker(view))
                && view.edit == null && view.attachment == null;
        String status = status(player, view, selected);
        boolean reply = view.reply != null || view.edit != null;
        if (status.isEmpty() && reply) {
            status = view.edit != null ? word(player, "Редактирование сообщения", "Editing message")
                    : word(player, "Ответ на сообщение", "Replying to a message");
        }
        String callSummary = backend.callSummary(player);
        int callHeight = callSummary == null || callSummary.isBlank() ? 0 : 16;
        int composerHeight = picker && selected.writable() ? DRAFT_HEIGHT + 4 + pickerHeight(view) : DRAFT_HEIGHT;
        int statusHeight = status.isEmpty() ? 0 : 24;
        int feedHeight = Math.clamp(172 - 34 - composerHeight - statusHeight - callHeight, 20, feedHeight(rows));
        int height = 34 + feedHeight + composerHeight + statusHeight + callHeight;
        boolean viewport = viewportAvailable.test(player);
        var root = UiNodes.node("root", COLUMN).size(WIDTH, height).text("ExpertChat")
                .tooltip(viewport ? UiDocument.VIEWPORT_WINDOW : FLAT_WINDOW).presentation(style(player));
        root.add(UiNodes.node("workspace", ROW).size(WIDTH, height).tooltip(viewport ? UiDocument.GROW : "")
                .add(sidebar(player, view, conversations, selected, height),
                        thread(player, view, selected, rows, feedHeight, status, reply, picker, viewport, callSummary)).build());
        return new UiDocument(MESSENGER, viewport ? Math.min(view.schema, UiDocument.SCHEMA) : 33, root.build());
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
        var sidebar = UiNodes.node("sidebar", COLUMN).size(SIDEBAR, height).insets(2, 0, 5, 0, 4)
                .add(heading.build(), search("channel-search", view.navSearch, 0, 0, SIDEBAR, word(player, "Поиск чатов", "Find a chat")));
        String query = view.navSearch.toLowerCase(Locale.ROOT);
        var visible = conversations.stream().filter(entry -> entry.label().toLowerCase(Locale.ROOT).contains(query)
                || title(player, entry).toLowerCase(Locale.ROOT).contains(query)
                || entry.id().toLowerCase(Locale.ROOT).contains(query)).limit(192).toList();
        var direct = visible.stream().filter(Conversation::direct).toList();
        int navHeight = Math.max(14, visible.size() * 18 - 4 + (direct.isEmpty() ? 0 : 14));
        var list = UiNodes.node("nav-scroll", SCROLL).size(SIDEBAR, Math.min(navHeight, Math.max(104, height - 38)));
        if (visible.isEmpty()) list.add(text("none", word(player, "Чаты не найдены", "No chats found"), SIDEBAR, 14));
        addConversations(player, list, visible.stream().filter(entry -> !entry.direct()).toList(), selected);
        if (!direct.isEmpty()) {
            list.add(text("direct-chats", word(player, "Личные", "Direct messages"), SIDEBAR, 10));
            addConversations(player, list, direct, selected);
        }
        return sidebar.add(list.build()).build();
    }

    private void addConversations(Player player, UiNodes.Builder list, List<Conversation> entries, Conversation selected) {
        for (Conversation entry : entries) {
            boolean active = entry.id().equals(selected.id());
            String key = "channel-" + scopeKey(entry.id());
            String name = title(player, entry);
            String mark = channelMark(entry);
            list.add(UiNodes.node(key, ROW).size(SIDEBAR, 14).text(name).tooltip(name)
                    .selected(active).action(action("channel"))
                    .add(label(key + "-label", (active ? "› " : "") + mark + " " + name, 1, 3, SIDEBAR - 7, 10)).build());
        }
    }

    private UiDocument.Node thread(Player player, Window view, Conversation selected, List<MeasuredList.Row> rows,
                                   int feedHeight, String status, boolean reply, boolean picker, boolean viewport,
                                   String callSummary) {
        String title = title(player, selected);
        int callHeight = callSummary == null || callSummary.isBlank() ? 0 : 16;
        var pane = UiNodes.node("thread", COLUMN).size(THREAD, 172 + callHeight).tooltip(viewport ? UiDocument.GROW : "");
        if (callHeight != 0) {
            pane.add(UiNodes.node("active-call", BUTTON).size(THREAD, 14).text(callSummary)
                    .tooltip(word(player, "Открыть активный звонок", "Open active call"))
                    .action(action("calls")).build());
        }
        pane.add(surface("thread-accent", 0, 0, THREAD, 1, color(selected)), threadHeader(player, view, selected, viewport));
        var sides = new StringBuilder(BUBBLE_SIDES);
        var viewer = player.getUniqueId();
        for (Row row : view.rows) sides.append(viewer.equals(row.authorId()) ? '1' : '0');
        pane.add(UiNodes.node("history", MEASURED_LIST).size(THREAD, feedHeight).action(action("history")).text(title)
                .tooltip(sides.toString())
                .measuredList(new MeasuredList(view.generation, view.before, view.after, PAGE_SIZE, ROW_HEIGHT, true, rows)).build());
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
                .add(text("thread-title", channelMark(selected) + " " + title(player, selected), infoWidth, 10),
                        text("thread-audience", audience(player, selected), infoWidth, 10));
        var header = UiNodes.node("thread-header", ROW).size(THREAD, 21).add(info.build());
        if (view.searchOpen) {
            header.add(search("search", view.search, 0, 0, 73, word(player, "Поиск по переписке", "Search messages")),
                    toolArea("search-tools", tool("history-search", 0, 0, "×", word(player, "Закрыть поиск", "Close search"))));
        } else {
            if (!call.isEmpty()) header.add(UiNodes.node("conversation-call", BUTTON).size(70, 14)
                    .text(call).action(action("conversation-call")).build());
            header.add(toolArea("search-tools", tool("history-search", 0, 0, "⌕", word(player, "Поиск по переписке", "Search messages"))));
        }
        return header.build();
    }

    private UiDocument.Node composer(Player player, Window view, boolean picker, boolean viewport) {
        int maxText = Math.clamp(backend.maxDraftCodePoints(player), 1, 2047);
        boolean buttons = viewport && view.edit == null && view.attachment == null;
        boolean send = view.schema >= dev.expertbridge.api.ChatSurface.INLINE_SCHEMA;
        int draftWidth = buttons ? THREAD - (view.schema >= 38 ? 108 : 144) : !picker && view.attachment != null ? THREAD - TOOL_SIZE - 4 : THREAD;
        if (send) draftWidth -= 25;
        var inputRow = UiNodes.node(picker || viewport ? "compose-input" : "composer", ROW).size(THREAD, DRAFT_HEIGHT)
                .add(UiNodes.node("draft", LOCAL_DRAFT).size(draftWidth, DRAFT_HEIGHT)
                        .text(word(player, "Сообщение…", "Message…"))
                        .tooltip(word(player, "Enter — отправить · Shift+Enter — новая строка",
                                "Enter to send · Shift+Enter for a new line"))
                        .action(action("submit"))
                        .draft(new UiDraft(scopeKey(view.conversation), Math.min(4094, maxText * 4), maxText, true,
                                view.reply == null ? "" : view.reply.toString(),
                                view.attachment == null ? List.of() : List.of(view.attachment.toString()))).build());
        if (buttons && view.schema >= 38) {
            inputRow.add(attachmentButton(player, view, UploadKind.PHOTO, backend.allowsAttachment(player, view.conversation, "IMAGE")),
                    UiNodes.node("attach-expressions", BUTTON).size(32, DRAFT_HEIGHT)
                            .text(word(player, "Эмодзи, GIF и стикеры", "Emoji, GIFs and stickers"))
                            .tooltip("bridge.icon/1:expressions").buttonState(expressionPicker(view))
                            .action(action("attach-expressions")).build(),
                    attachmentButton(player, view, UploadKind.VOICE, backend.allowsAttachment(player, view.conversation, "VOICE")));
        } else if (buttons) {
            for (UploadKind kind : List.of(UploadKind.PHOTO, UploadKind.VOICE, UploadKind.GIF, UploadKind.STICKER))
                inputRow.add(attachmentButton(player, view, kind, backend.allowsAttachment(player, view.conversation, kind.content)));
        } else if (view.attachment != null) {
            inputRow.add(toolArea("attachment-tools", tool("clear-attachment", 0, 0, "×", word(player, "Снять вложение", "Remove attachment"))));
        }
        if (send) inputRow.add(UiNodes.node("send-draft", BUTTON).size(22, DRAFT_HEIGHT)
                .text(word(player, "Отправить", "Send")).tooltip("bridge.icon/1:send:draft").action(action("submit")).build());
        if (!picker) return inputRow.build();
        var container = UiNodes.node("composer", COLUMN).size(THREAD, DRAFT_HEIGHT + 4 + pickerHeight(view));
        if (expressionPicker(view)) return container.add(expressions(player, view), inputRow.build()).build();
        var pickerNode = view.uploadKind == UploadKind.STICKER ? stickers(player, view) : upload(player, view);
        return container.add(inputRow.build(), pickerNode).build();
    }

    private static boolean expressionPicker(Window view) {
        return view.schema >= 38 && view.uploadKind != null && view.uploadKind.expressions();
    }

    private static int pickerHeight(Window view) {
        int height = switch (view.uploadKind == null ? UploadKind.PHOTO : view.uploadKind) {
            case STICKER -> STICKER_HEIGHT;
            case EMOJI -> 48;
            default -> ATTACHMENT_HEIGHT;
        };
        return expressionPicker(view) ? height + EXPRESSION_TABS_HEIGHT + COLUMN_GAP : height;
    }

    private UiDocument.Node upload(Player player, Window view) {
        if (view.input == null) return text("upload-status", word(player, "Подключаю загрузку…", "Preparing upload…"), THREAD, ATTACHMENT_HEIGHT);
        String label = switch (view.uploadKind == null ? UploadKind.PHOTO : view.uploadKind) {
            case VOICE -> word(player, "Голосовое сообщение", "Voice message");
            case GIF -> "GIF";
            default -> word(player, "Фото", "Photo");
        };
        return UiNodes.node("attach", ATTACHMENT_INPUT).size(THREAD, ATTACHMENT_HEIGHT)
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
            case GIF -> "GIF";
            case STICKER -> word(player, "Стикеры", "Stickers");
            case EMOJI -> word(player, "Эмодзи", "Emoji");
        };
        String hint = switch (kind) {
            case PHOTO -> "bridge.icon/1:photo";
            case VOICE -> "bridge.icon/1:microphone";
            default -> label;
        };
        boolean available = kind == UploadKind.STICKER ? view.stickersAvailable : view.mediaAvailable;
        return UiNodes.node(key, BUTTON).size(32, DRAFT_HEIGHT).text(label).tooltip(view.schema >= 38 ? hint : label)
                .enabled(available && permitted).buttonState(view.uploadKind == kind).action(action(key)).build();
    }

    private static UiDocument.Node toolArea(String key, UiDocument.Node button) {
        return UiNodes.node(key, CANVAS).size(TOOL_SIZE, 14).canvas(new UiCanvas.Scene(List.of())).add(button).build();
    }

    private static String channelMark(Conversation conversation) {
        return switch (conversation.id()) {
            case "local" -> "[L]";
            case "global" -> "[G]";
            default -> conversation.direct() ? "@" : "#";
        };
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

    private static int color(Conversation conversation) {
        if (conversation.radius() >= 0) return LOCAL;
        return conversation.symbol().isEmpty() ? 0xFF79DFFF : GLOBAL;
    }

    private static UiDocument.Node surface(String key, int x, int y, int width, int height, int color) {
        var edge = new UiCanvas.Mark("edge", UiCanvas.Shape.LINE,
                List.of(new UiCanvas.Point(.01, 0), new UiCanvas.Point(.99, 0)), 0, .012, color, UiCanvas.Motion.STILL);
        return UiNodes.node(key, CANVAS).at(x, y).size(width, height).canvas(new UiCanvas.Scene(List.of(edge))).build();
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
        if (view.rows.isEmpty() && !view.search.isEmpty()) return word(player, "Ничего не найдено.", "No matching messages.");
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
        return new MeasuredList.Row(row.id().toString(), row.version(), limit(body.toString(), 1024),
                menu(player, conversation, row), row.attachmentId() == null || !showMedia && !"VOICE".equalsIgnoreCase(row.kind())
                        ? null : view.mediaRefs.get(row.attachmentId()));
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
        add(player, conversation, row, items, "card", "Открыть карточку", "View snapshot");
        return new ActionMenu(items);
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
            case "card" -> "CARD".equalsIgnoreCase(row.kind());
            default -> false;
        };
    }

    boolean isImage(Row row) {
        return Set.of("IMAGE", "GIF", "STICKER").stream().anyMatch(value -> value.equalsIgnoreCase(row.kind()));
    }

    UiDocument settings(Player player, int schema) {
        var body = UiNodes.node("settings-scroll", SCROLL).size(246, 145);
        boolean voiceVolume = schema >= dev.expertbridge.api.ChatSurface.INLINE_SCHEMA;
        if (voiceVolume) {
            body.add(text("sound-heading", word(player, "Звук", "Audio"), 242, 11),
                    UiNodes.node("voice-note-volume", SLIDER).size(242, 18)
                            .text(word(player, "Громкость голосовых (%)", "Voice note volume (%)"))
                            .tooltip(dev.expertbridge.api.MediaView.VOICE_VOLUME).number(100, 0, 100, 1).build());
        }
        body.add(text("appearance-heading", word(player, "Оформление", "Appearance"), 242, 11),
                choice("theme", word(player, "Тема", "Theme"), backend.preference(player, "theme", "dark"),
                        List.of(option("dark", word(player, "Тёмная", "Dark")), option("light", word(player, "Светлая", "Light")))),
                choice("quality", word(player, "Детализация стекла", "Glass quality"), backend.preference(player, "quality", "high"),
                        List.of(option("high", word(player, "С преломлением", "With refraction")),
                                option("balanced", word(player, "Только размытие", "Blur only")), option("low", word(player, "Матовый фон", "Solid")))),
                choice("accent", word(player, "Акцент", "Accent"), accentChoice(backend.preference(player, "accent", "#79DFFF")),
                        List.of(option("blue", word(player, "Голубой", "Blue")), option("lilac", word(player, "Лиловый", "Lilac")),
                                option("pink", word(player, "Розовый", "Pink")))),
                toggle(player, "glass", "Стекло", "Glass", true),
                toggle(player, "blur", "Размытие фона", "Background blur", true),
                toggle(player, "reducedmotion", "Уменьшить движение", "Reduce motion", false),
                text("content-heading", word(player, "Сообщения", "Messages"), 242, 11),
                toggle(player, "showimages", "Показывать изображения", "Show images", true),
                toggle(player, "gifautoplay", "Автозапуск GIF", "Autoplay GIFs", false),
                toggle(player, "typing", "Сообщать, что я печатаю", "Share typing activity", true),
                toggle(player, "showtyping", "Показывать печатающих", "Show who is typing", true),
                text("notice-heading", word(player, "Уведомления и звонки", "Notifications and calls"), 242, 11),
                toggle(player, "mentions", "Упоминания", "Mentions", true),
                toggle(player, "notifications", "Уведомления каналов", "Channel notifications", true),
                toggle(player, "calls", "Входящие звонки", "Incoming calls", true),
                toggle(player, "groupcalls", "Групповые приглашения", "Group invitations", true));
        return new UiDocument(SETTINGS, voiceVolume ? dev.expertbridge.api.ChatSurface.INLINE_SCHEMA : 33, UiNodes.node("root", PANEL).size(246, 145)
                .text(word(player, "Настройки ExpertChat", "ExpertChat settings")).tooltip(FLAT_WINDOW).presentation(style(player)).add(body.build()).build());
    }

    boolean validPreference(String key, String value) {
        if (TOGGLES.contains(key)) return value.equals("false") || value.equals("true");
        return switch (key) {
            case "theme" -> value.equals("dark") || value.equals("light");
            case "quality" -> Set.of("high", "balanced", "low").contains(value);
            case "accent" -> Set.of("blue", "lilac", "pink").contains(value);
            default -> false;
        };
    }

    String preferenceValue(String key, String value) {
        if (!key.equals("accent")) return value;
        return switch (value) {
            case "lilac" -> "#C8B6FF";
            case "pink" -> "#FF99C8";
            default -> "#79DFFF";
        };
    }

    private static String accentChoice(String rgb) {
        return switch (rgb.toUpperCase(Locale.ROOT)) {
            case "#C8B6FF" -> "lilac";
            case "#FF99C8" -> "pink";
            default -> "blue";
        };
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
        return new UiDocument(MESSENGER, 33, root.build());
    }

    UiDocument createChannel(Player player, Window view) {
        int width = 228;
        int height = 88;
        String heading = view.pickingGroup ? word(player, "Новый групповой чат", "New group chat")
                : word(player, "Новый канал", "New channel");
        return new UiDocument(MESSENGER, 33, UiNodes.node("root", PANEL).size(width, height)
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
        return new UiDocument(Dev38Messenger.CARD, 33, root.build());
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
        boolean light = backend.preference(player, "theme", "dark").equals("light");
        boolean reduced = Boolean.parseBoolean(backend.preference(player, "reducedmotion", "false"));
        String level = backend.preference(player, "quality", "high");
        boolean enabled = !level.equals("low") && Boolean.parseBoolean(backend.preference(player, "glass", "true"));
        boolean blur = Boolean.parseBoolean(backend.preference(player, "blur", "true"));
        String accent = backend.preference(player, "accent", "#79DFFF");
        int color = accent.matches("#[0-9a-fA-F]{6}") ? Integer.parseInt(accent.substring(1), 16) : 0x79DFFF;
        GlassMaterial glass = enabled ? new GlassMaterial(light ? 0xECF1F1FA : 0xE4131B2B,
                0x88000000 | color, 45, blur, !reduced && blur, blur && level.equals("high") ? 2 : 0) : null;
        var base = light ? LIGHT : DARK;
        int foregroundAccent = light ? 0xFF000000 | (color & 0xFCFCFC) >>> 2 : 0xFF000000 | color;
        var theme = new UiPresentation.Theme(enabled ? base.background() : base.background() | 0xFF000000,
                base.panel(), base.elevated(), base.border(), base.text(), base.muted(), foregroundAccent,
                base.selected(), foregroundAccent, base.error(), base.success());
        return new UiPresentation(theme, reduced, false, 0, 140,
                glass, reduced ? null : new UiTransition(UiTransition.Effect.FADE, 170));
    }

    private UiDocument.Node toggle(Player player, String key, String ru, String en, boolean initial) {
        return choice(key, word(player, ru, en), backend.preference(player, key, Boolean.toString(initial)),
                List.of(option("true", word(player, "Вкл.", "On")), option("false", word(player, "Выкл.", "Off"))));
    }

    private static UiDocument.Node choice(String key, String title, String selected, List<UiDocument.Option> options) {
        String valid = options.stream().filter(entry -> entry.value().equalsIgnoreCase(selected)).findFirst()
                .orElse(options.getFirst()).value();
        return UiNodes.node(key, DROPDOWN).size(242, 16).text(title).action(action(key)).choices(options, valid).build();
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

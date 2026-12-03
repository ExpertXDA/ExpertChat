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
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static dev.expertbridge.api.UiDocument.Kind.*;
import static ru.expertchat.bridge.Dev38Messenger.*;

final class Dev38MessengerLayout {
    private static final int WIDTH = 506;
    private static final int SIDE_WIDTH = 119;
    private static final int FEED_WIDTH = WIDTH - SIDE_WIDTH - 4;
    private static final int FEED_HEIGHT = 95;
    private static final int ATTACHMENT_WIDTH = 156;
    private static final int COMPOSER_HEIGHT = 44;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.systemDefault());
    private static final Set<String> TOGGLES = Set.of("reducedmotion", "gifautoplay", "mentions", "notifications", "calls",
            "groupcalls", "typing", "showtyping", "showimages", "glass", "blur");
    private static final UiPresentation.Theme DARK = new UiPresentation.Theme(0xDF10101D, 0xFF1D2033, 0xFF262941,
            0xFF535575, 0xFFF3F5FF, 0xFFAEB5CF, 0xFF79DFFF, 0xFFC8B6FF, 0xFFE0D4FF, 0xFFFF9998, 0xFF94DFC2);
    private static final UiPresentation.Theme LIGHT = new UiPresentation.Theme(0xECF1F1FA, 0xFFE4E7F5, 0xFFD8DDF1,
            0xFF727A9B, 0xFF161827, 0xFF4F5671, 0xFF005D78, 0xFF554088, 0xFF45316B, 0xFF982C37, 0xFF24694B);

    private final Backend backend;

    Dev38MessengerLayout(Backend backend) {
        this.backend = backend;
    }

    UiDocument messenger(Player player, Window view, List<Conversation> conversations, Conversation selected) {
        var root = UiNodes.node("root", COLUMN).size(WIDTH, 191).text("ExpertChat").presentation(style(player));
        var toolbar = UiNodes.node("toolbar", ROW).size(WIDTH, 18);
        toolbar.add(text("search-label", word(player, "История", "History"), 62, 18),
                UiNodes.node("search", SEARCH).size(WIDTH - 236, 18).text(view.search)
                        .tooltip(word(player, "Поиск по истории", "Search messages")).action(action("search")).build(),
                button("direct", 75, word(player, "Новый чат", "New chat")),
                button("settings", 87, word(player, "Настройки", "Settings")));
        root.add(toolbar.build());

        var nav = UiNodes.node("channels", COLUMN).size(SIDE_WIDTH - 4, FEED_HEIGHT).insets(0, 0, 3, 0, 3);
        String query = view.navSearch.toLowerCase(Locale.ROOT);
        var ordered = conversations.stream().filter(entry -> entry.label().toLowerCase(Locale.ROOT).contains(query)
                || entry.id().toLowerCase(Locale.ROOT).contains(query)).limit(192).toList();
        for (Conversation entry : ordered) {
            String key = "channel-" + scopeKey(entry.id());
            String label = limit(entry.label(), 76);
            if (entry.id().equals(selected.id())) label = "› " + label;
            nav.add(UiNodes.node(key, BUTTON).size(SIDE_WIDTH - 5, 18).text(label).tooltip(limit(entry.label(), 120))
                    .buttonState(entry.id().equals(selected.id())).action(action("channel")).build());
        }
        var navViewport = UiNodes.node("nav-scroll", SCROLL).size(SIDE_WIDTH, FEED_HEIGHT - 36).add(nav.build()).build();
        var sidebar = UiNodes.node("sidebar", COLUMN).size(SIDE_WIDTH, FEED_HEIGHT)
                .add(text("channel-search-label", word(player, "Найти чат", "Find a chat"), SIDE_WIDTH - 3, 10),
                        UiNodes.node("channel-search", SEARCH).size(SIDE_WIDTH - 3, 18).text(view.navSearch)
                                .action(action("channel-search")).build(), navViewport).build();
        List<MeasuredList.Row> rows = renderRows(player, selected, view);
        var feed = UiNodes.node("history", MEASURED_LIST).size(FEED_WIDTH, FEED_HEIGHT)
                .text(limit(selected.label(), 120)).action(action("history"))
                .measuredList(new MeasuredList(view.generation, view.before, view.after, PAGE_SIZE, 27, true, rows)).build();
        root.add(UiNodes.node("content", ROW).size(WIDTH, FEED_HEIGHT).add(sidebar, feed).build());

        String status = status(player, view, selected);
        var footer = UiNodes.node("status-row", ROW).size(WIDTH, 16)
                .add(text("status", status, WIDTH - 178, 15), button("refresh", 76, word(player, "Обновить", "Refresh")));
        if (view.reply != null || view.edit != null) {
            footer.add(button("clear-reply", 87, word(player, "Отменить", "Cancel")));
        }
        root.add(footer.build());

        if (selected.writable()) {
            int maxText = Math.clamp(backend.maxDraftCodePoints(player), 1, 2047);
            boolean input = view.input != null && view.edit == null && view.attachment == null;
            var composer = UiNodes.node("composer", ROW).size(WIDTH, COMPOSER_HEIGHT)
                    .add(UiNodes.node("draft", LOCAL_DRAFT).size(input || view.attachment != null ? WIDTH - ATTACHMENT_WIDTH - 4 : WIDTH, COMPOSER_HEIGHT)
                            .text(word(player, "Сообщение… Enter — отправить", "Message… Enter to send"))
                            .action(action("submit"))
                            .draft(new UiDraft(scopeKey(view.conversation), Math.min(4094, maxText * 4), maxText, true,
                                    view.reply == null ? "" : view.reply.toString(),
                                    view.attachment == null ? List.of() : List.of(view.attachment.toString()))).build());
            if (input) {
                composer.add(UiNodes.node("attach", ATTACHMENT_INPUT).size(ATTACHMENT_WIDTH, COMPOSER_HEIGHT)
                        .text(word(player, "Вложение", "Attachment")).action(action("attach")).attachment(view.input).build());
            } else if (view.attachment != null) {
                composer.add(button("clear-attachment", ATTACHMENT_WIDTH, word(player, "Снять вложение", "Remove attachment")));
            }
            root.add(composer.build());
        }
        return new UiDocument(MESSENGER, 33, root.build());
    }

    private String status(Player player, Window view, Conversation selected) {
        if (!view.status.isEmpty()) return limit(view.status, 160);
        String activity = backend.activityLabel(player, view.conversation);
        if (activity != null && !activity.isBlank()) return limit(activity, 160);
        if (!view.loaded) return word(player, "Загрузка истории…", "Loading history…");
        if (view.rows.isEmpty() && !view.search.isEmpty()) return word(player, "Ничего не найдено.", "No matching messages.");
        if (!selected.writable()) return word(player, "Только чтение", "Read only");
        if (view.rows.isEmpty()) return word(player, "В этой переписке пока пусто.", "No messages in this conversation yet.");
        return "";
    }

    private List<MeasuredList.Row> renderRows(Player player, Conversation conversation, Window view) {
        return view.rows.stream().map(row -> measuredRow(player, conversation, view, row)).toList();
    }

    MeasuredList.Row measuredRow(Player player, Conversation conversation, Window view, Row row) {
        boolean showMedia = Boolean.parseBoolean(backend.preference(player, "showimages", "true"));
        StringBuilder body = new StringBuilder();
        if (row.pinned()) body.append(word(player, "Закреплено · ", "Pinned · "));
        body.append(row.author()).append("  ·  ").append(TIME.format(row.created())).append('\n');
        if (row.replyId() != null) view.rows.stream().filter(other -> other.id().equals(row.replyId())).findFirst()
                .ifPresent(other -> body.append("↪ ").append(limit(other.author() + ": " + other.text(), 95)).append('\n'));
        body.append(row.text());
        if (row.reactions() != null && !row.reactions().isBlank()) body.append("  ").append(row.reactions());
        return new MeasuredList.Row(row.id().toString(), row.version(), limit(body.toString(), 1024),
                menu(player, conversation, row), !showMedia || row.attachmentId() == null ? null : view.mediaRefs.get(row.attachmentId()));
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
            case "pin" -> player.hasPermission("expertchat.moderate");
            case "report" -> !own && player.hasPermission("expertchat.report");
            case "card" -> "CARD".equalsIgnoreCase(row.kind());
            default -> false;
        };
    }

    boolean isImage(Row row) {
        return Set.of("IMAGE", "GIF", "STICKER").stream().anyMatch(value -> value.equalsIgnoreCase(row.kind()));
    }

    UiDocument settings(Player player) {
        var body = UiNodes.node("settings-controls", COLUMN).size(300, 204).insets(2, 0, 2, 0, 5);
        body.add(choice("theme", word(player, "Тема", "Theme"), backend.preference(player, "theme", "dark"),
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
                toggle(player, "showimages", "Показывать изображения", "Show images", true),
                toggle(player, "gifautoplay", "Автозапуск GIF", "Autoplay GIFs", false),
                toggle(player, "typing", "Сообщать, что я печатаю", "Share typing activity", true),
                toggle(player, "showtyping", "Показывать печатающих", "Show who is typing", true),
                toggle(player, "mentions", "Упоминания", "Mentions", true),
                toggle(player, "notifications", "Уведомления каналов", "Channel notifications", true),
                toggle(player, "calls", "Входящие звонки", "Incoming calls", true),
                toggle(player, "groupcalls", "Групповые приглашения", "Group invitations", true));
        var viewport = UiNodes.node("settings-scroll", SCROLL).size(300, 160).add(body.build()).build();
        return new UiDocument(SETTINGS, 33, UiNodes.node("root", COLUMN).size(300, 160)
                .text(word(player, "ExpertChat · Настройки", "ExpertChat · Settings")).presentation(style(player)).add(viewport).build());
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

    UiDocument direct(Player player) { return direct(player, word(player, "Введите точный ник игрока.", "Enter the player's exact name.")); }

    UiDocument direct(Player player, String status) {
        var input = UiNodes.node("direct-name", TEXT_FIELD).size(218, 22).text("").action(action("direct-name")).build();
        return new UiDocument(DIRECT, 33, UiNodes.node("root", COLUMN).size(218, 84)
                .text(word(player, "ExpertChat · Новый диалог", "ExpertChat · New conversation")).presentation(style(player))
                .add(text("player-name", word(player, "Ник игрока", "Player name"), 218, 11), input,
                        button("direct-open", 115, word(player, "Открыть диалог", "Open conversation")),
                        text("direct-status", status, 218, 24)).build());
    }

    UiDocument card(Player player, List<String> slots, boolean nativeGrid) {
        List<String> visible = slots.stream().limit(54).map(value -> value == null || value.length() > 4096 ? "" : value).toList();
        int columns = Math.min(9, visible.size());
        var grid = new UiItemGrid(columns, visible);
        int width = Math.max(176, columns * 18);
        int height = grid.rows() * 18;
        var root = UiNodes.node("root", PANEL).size(width, height + 10)
                .text(word(player, "ExpertChat · Снимок", "ExpertChat · Snapshot")).presentation(style(player));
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

    private UiPresentation style(Player player) {
        boolean light = backend.preference(player, "theme", "dark").equals("light");
        boolean reduced = Boolean.parseBoolean(backend.preference(player, "reducedmotion", "false"));
        String level = backend.preference(player, "quality", "high");
        boolean enabled = !level.equals("low") && Boolean.parseBoolean(backend.preference(player, "glass", "true"));
        boolean blur = Boolean.parseBoolean(backend.preference(player, "blur", "true"));
        String accent = backend.preference(player, "accent", "#79DFFF");
        int color = accent.matches("#[0-9a-fA-F]{6}") ? Integer.parseInt(accent.substring(1), 16) : 0x79DFFF;
        GlassMaterial glass = enabled ? new GlassMaterial(light ? 0xECF1F1FA : 0xD71C1930,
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
        return UiNodes.node(key, DROPDOWN).size(292, 19).text(title).action(action(key)).choices(options, valid).build();
    }

    private static UiDocument.Option option(String id, String label) { return new UiDocument.Option(id, label, true); }

    private static UiDocument.Node button(String key, int width, String label) {
        return UiNodes.node(key, BUTTON).size(width, 18).text(label).action(action(key)).build();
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

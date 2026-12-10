package ru.expertchat.bridge;

import dev.expertbridge.api.ActionId;
import dev.expertbridge.api.Subscription;
import dev.expertbridge.api.UiCanvas;
import dev.expertbridge.api.UiDocument;
import dev.expertbridge.api.UiNodes;
import dev.expertbridge.api.UiLiveVideo;
import dev.expertbridge.api.UiPlayerPortrait;
import dev.expertbridge.api.UiVoiceParticipant;
import dev.expertbridge.api.Uis;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import ru.expertchat.voice.CallService;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static dev.expertbridge.api.UiDocument.Kind.*;

/** Projects the live call and invitation state into the Bridge UI. CallService owns every action. */
public final class CallPanel implements AutoCloseable {
    private static final ActionId PAGE = action("room");
    private static final int WIDTH = 218;
    private static final int IDLE_WIDTH = 186;
    private static final String COMPACT_WINDOW = "bridge.window/flat/compact/1";
    private final CallService calls;
    private final Uis uis;
    private final Uis.Owner owner;
    private final Dev38Messenger messenger;
    private final Function<UUID, String> voiceRoute;
    private final Subscription actions;
    private final Subscription closes;
    private final Map<UUID, Window> windows = new HashMap<>();
    private final PlasmoGroups plasmoGroups = new PlasmoGroups();

    private static final class Window {
        UUID session;
        CallService.RoomView room;
        List<String> labels = List.of();
        List<String> invitees = List.of();
        boolean picker;
        boolean fromMessenger;
        boolean viewingVideo;
        boolean canFloatVideo;
        boolean videoControls;
        PlasmoGroups.Catalogue catalogue;
        UUID videoChannel;
        UUID nativeAudioChannel;
        String pendingSwitch;
        String search = "";
    }

    public CallPanel(CallService calls, Uis uis, Uis.Owner owner, Dev38Messenger messenger,
                     Function<UUID, String> voiceRoute) {
        this.calls = calls;
        this.uis = uis;
        this.messenger = messenger;
        this.voiceRoute = voiceRoute;
        this.owner = owner;
        actions = owner.onAction(this::onAction);
        closes = owner.onClose(event -> windows.computeIfPresent(event.player(),
                (id, window) -> event.session().equals(window.session) ? null : window));
    }

    public boolean open(Player player) {
        if (!calls.available() || !player.hasPermission("expertchat.call")) return false;
        var peer = uis.capabilities(player.getUniqueId());
        if (peer.isEmpty()) return false;
        UUID id = player.getUniqueId();
        var previous = windows.get(id);
        if (previous != null && isCallScreen(id, previous)) return true;
        var window = new Window();
        window.fromMessenger = messenger.isOpen(player);
        refreshView(player, window);
        var document = document(player, window);
        if (!peer.get().supports(document)) return false;
        try {
            window.session = window.fromMessenger ? messenger.openChild(player, document).orElse(null)
                    : owner.open(id, document);
        } catch (IllegalStateException unavailable) {
            return false;
        }
        if (window.session == null) return false;
        windows.put(id, window);
        return true;
    }

    public void refresh() {
        for (var id : List.copyOf(windows.keySet())) {
            var window = windows.get(id);
            var player = Bukkit.getPlayer(id);
            if (window == null) continue;
            if (player == null || !player.hasPermission("expertchat.call") || !calls.available()) {
                windows.remove(id);
                owner.close(id, window.session);
                continue;
            }
            // A window is absent from document() until the client acknowledges its first snapshot.
            var visible = owner.document(id, window.session);
            if (visible.isEmpty()) continue;
            if (!PAGE.equals(visible.get().template())) {
                windows.remove(id, window);
            } else if (refreshView(player, window)) {
                update(player, window);
            }
        }
    }

    private boolean isCallScreen(UUID player, Window window) {
        return owner.document(player, window.session).filter(document -> PAGE.equals(document.template())).isPresent();
    }

    private boolean refreshView(Player player, Window window) {
        var room = calls.room(player);
        var capabilities = uis.capabilities(player.getUniqueId());
        window.canFloatVideo = capabilities.filter(peer -> peer.schema() >= 35).isPresent();
        var video = capabilities
                .filter(peer -> peer.schema() >= 34
                        && peer.components().getOrDefault(UiDocument.Surface.WINDOW, Set.of()).contains(LIVE_VIDEO))
                .map(peer -> calls.videoChannel(player)).orElse(null);
        var audio = capabilities.filter(peer -> peer.schema() >= 36
                        && peer.components().getOrDefault(UiDocument.Surface.WINDOW, Set.of()).contains(VOICE_PARTICIPANT))
                .map(peer -> calls.nativeAudioChannel(player)).orElse(null);
        boolean audioChanged = !Objects.equals(window.nativeAudioChannel, audio);
        window.nativeAudioChannel = audio;
        boolean videoChanged = !Objects.equals(window.videoChannel, video);
        boolean controls = video != null && capabilities.filter(peer -> peer.schema() >= 37).isPresent();
        boolean controlsChanged = window.videoControls != controls;
        window.videoControls = controls;
        if (videoChanged) window.viewingVideo = false;
        window.videoChannel = video;
        var labels = room.participants().stream().map(member -> member.id() == null ? "" : voiceRoute.apply(member.id())).toList();
        var oldCatalogue = window.catalogue;
        if (oldCatalogue != null) window.catalogue = plasmoGroups.catalogue(player);
        String previousSwitch = window.pendingSwitch;
        window.pendingSwitch = calls.pendingSwitch(player);
        boolean wasPicking = window.picker;
        if (window.picker && (room.invited() || room.id() != null && (!room.group() || !room.organizer()))) window.picker = false;
        var invitees = window.picker ? candidates(player, room, window.search) : List.<String>of();
        boolean changed = controlsChanged || audioChanged || videoChanged || !room.equals(window.room) || !labels.equals(window.labels)
                || !invitees.equals(window.invitees) || wasPicking != window.picker
                || !Objects.equals(oldCatalogue, window.catalogue) || !Objects.equals(previousSwitch, window.pendingSwitch);
        window.room = room;
        window.labels = labels;
        window.invitees = invitees;
        return changed;
    }

    private static List<String> candidates(Player viewer, CallService.RoomView room, String search) {
        var occupied = room.participants().stream().map(CallService.Participant::id).toList();
        var query = search.toLowerCase(Locale.ROOT);
        return Bukkit.getOnlinePlayers().stream().filter(player -> !player.equals(viewer) && viewer.canSee(player)
                        && !occupied.contains(player.getUniqueId()))
                .map(Player::getName).filter(name -> name.toLowerCase(Locale.ROOT).contains(query))
                .sorted(String.CASE_INSENSITIVE_ORDER).limit(32).toList();
    }

    private void onAction(Uis.Action event) {
        if (!PAGE.equals(event.template())) return;
        var window = windows.get(event.player());
        var player = Bukkit.getPlayer(event.player());
        if (window == null || player == null || !window.session.equals(event.session()) || !player.hasPermission("expertchat.call")
                || !owner.current(event.player(), event.session(), event.revision())) return;
        var current = calls.room(player);
        if (!current.equals(window.room)) {
            refreshView(player, window);
            update(player, window);
            return;
        }
        switch (event.key()) {
            case "switch-confirm" -> calls.confirmSwitch(player, window.pendingSwitch);
            case "switch-cancel" -> calls.cancelSwitch(player, window.pendingSwitch);
            case "plasmo-groups" -> window.catalogue = plasmoGroups.catalogue(player);
            case "plasmo-back" -> window.catalogue = null;
            case "plasmo-browse" -> player.performCommand("groups browse");
            case "plasmo-leave" -> {
                if (window.catalogue != null && window.catalogue.rows().stream().anyMatch(PlasmoGroups.Row::current)) {
                    player.performCommand("groups leave");
                }
            }
            case "chats" -> {
                owner.close(event.player(), window.session);
                messenger.open(player);
                return;
            }
            case "group" -> command(player, "group");
            case "mic" -> command(player, "mic");
            case "voice-devices" -> player.sendMessage(word(player, "Открой настройки аудио ExpertBridge в меню клиента.",
                    "Open audio settings in the ExpertBridge client menu."));
            case "watch" -> { if (!window.picker && window.videoChannel != null) window.viewingVideo = !window.viewingVideo; }
            case "accept" -> command(player, "accept");
            case "decline" -> command(player, "decline");
            case "leave" -> command(player, "leave");
            case "end" -> command(player, "end");
            case "start-direct" -> { if (current.id() == null) { window.picker = true; window.search = ""; } }
            case "invite" -> { if (current.group() && current.organizer()) { window.picker = true; window.search = ""; } }
            case "back" -> { window.picker = false; window.search = ""; }
            case "find" -> window.search = Dev38MessengerLayout.limit(event.value().strip(), 32);
            default -> {
                if (window.catalogue != null && event.key().startsWith("plasmo-join-")) {
                    if (current.id() != null) {
                        player.sendMessage(word(player, "Сначала выйди из звонка ExpertChat.", "Leave the ExpertChat call first."));
                    } else {
                        try { plasmoGroups.join(player, UUID.fromString(event.key().substring(12))); }
                        catch (IllegalArgumentException invalid) { return; }
                    }
                    refreshView(player, window);
                    update(player, window);
                    return;
                }
                if (!window.picker || !event.key().startsWith("person-")) return;
                var key = event.key().substring("person-".length());
                var choice = window.invitees.stream().filter(name -> name.equalsIgnoreCase(key)).findFirst();
                if (choice.isEmpty() || !candidates(player, current, window.search).contains(choice.get())) return;
                command(player, (current.id() == null ? "player " : "invite ") + choice.get());
                window.picker = false;
                window.search = "";
            }
        }
        refreshView(player, window);
        update(player, window);
    }

    private static void command(Player player, String text) { player.performCommand("expertchat:call " + text); }

    private void update(Player player, Window window) {
        UUID id = player.getUniqueId();
        if (!owner.updateLive(id, window.session, document(player, window))) {
            windows.remove(id, window);
            owner.close(id, window.session);
        }
    }

    private UiDocument document(Player player, Window window) {
        if (window.pendingSwitch != null) return switchDocument(player);
        if (window.catalogue != null) return groupDocument(player, window);
        var room = window.room;
        if (room.id() == null && !room.invited() && !window.picker) return idleDocument(player, window);
        int bodyHeight = Math.clamp(room.participants().size() * 29, 8, 87);
        if (window.picker) {
            int eligible = window.search.isEmpty() ? window.invitees.size() : candidates(player, room, "").size();
            bodyHeight = Math.clamp(23 + eligible * 19, 42, 90);
        }
        boolean showVideo = !window.picker && window.viewingVideo && window.videoChannel != null;
        if (showVideo) bodyHeight = Math.min(bodyHeight, 58);
        boolean showShare = !window.picker && window.videoControls;
        boolean showMicrophone = room.id() != null && !window.picker;
        int height = bodyHeight + 44 + (showVideo ? 96 : 0) + (showShare ? 18 : 0) + (showMicrophone ? 17 : 0);
        var root = UiNodes.node("call-root", PANEL).size(WIDTH, height)
                .text(word(player, "Звонки", "Calls")).tooltip(COMPACT_WINDOW)
                .presentation(messenger.presentation(player));
        var headline = room.id() == null
                ? window.picker ? word(player, "Кому позвонить", "Choose a player")
                : word(player, "Входящий от ", "Incoming from ") + room.inviter()
                : room.group() ? word(player, "Групповой звонок", "Group call") + " · " + room.participants().size()
                : word(player, "Личный звонок", "Direct call");
        boolean canWatch = !window.picker && window.videoChannel != null;
        if (canWatch && room.group()) headline = word(player, "Группа", "Group") + " · " + room.participants().size();
        int watchLeft = WIDTH - (window.fromMessenger ? 58 : 117);
        int headlineWidth = canWatch ? watchLeft - 15 : WIDTH - (window.fromMessenger ? 16 : 82);
        root.add(text("call-headline", headline, 8, 7, headlineWidth, 12));
        if (!window.fromMessenger) root.add(UiNodes.node("chats", BUTTON)
                .at(WIDTH - 67, 5).size(59, 14).text(word(player, "Чаты", "Chats")).action(action("chats")).build());
        if (canWatch) {
            root.add(UiNodes.node("watch", BUTTON).at(watchLeft, 5).size(46, 14)
                    .text(window.viewingVideo ? word(player, "Скрыть", "Hide") : word(player, "Смотреть", "Watch"))
                    .action(action("watch")).build());
        }
        if (showVideo) {
            root.add(UiNodes.node("call-video", LIVE_VIDEO).at(8, bodyHeight + 24).size(WIDTH - 16, 92)
                    .text(word(player, "Нет активного видео", "No live video"))
                    .liveVideo(new UiLiveVideo(window.videoChannel, null, window.canFloatVideo)).build());
        }
        if (showShare) {
            root.add(UiNodes.node("share-video", LIVE_VIDEO).at(8, height - (showMicrophone ? 55 : 38)).size(WIDTH - 16, 18)
                    .tooltip(UiLiveVideo.SHARE_BUTTON).liveVideo(new UiLiveVideo(window.videoChannel)).build());
        }
        if (window.picker) {
            root.add(UiNodes.node("find", SEARCH).at(8, 24).size(WIDTH - 16, 14).text(window.search)
                    .tooltip(word(player, "Ник или часть ника", "Player name")).action(action("find")).build());
            var list = UiNodes.node("candidates", SCROLL).at(8, 42).size(WIDTH - 16, bodyHeight - 23);
            if (window.invitees.isEmpty()) list.add(text("no-players", word(player, "Игроки не найдены", "No players found"), 0, 0, WIDTH - 22, 14));
            for (var name : window.invitees) {
                String key = "person-" + name.toLowerCase(Locale.ROOT);
                list.add(UiNodes.node(key, ROW).size(WIDTH - 22, 15).text(name).selected(false).action(action(key))
                        .add(text(key + "-name", name, 2, 0, WIDTH - 32, 12)).build());
            }
            root.add(UiNodes.node("call-picker", PANEL).size(WIDTH, height).add(list.build()).build());
        } else if (room.id() != null) {
            var roster = UiNodes.node("roster", SCROLL).at(8, 22).size(WIDTH - 16, bodyHeight);
            for (int index = 0; index < room.participants().size(); index++) {
                var member = room.participants().get(index);
                var row = UiNodes.node("participant-" + index, PANEL).size(WIDTH - 22, 26);
                if (member.id() != null && member.name().matches("[A-Za-z0-9_]{1,16}")) {
                    row.add(UiNodes.node("portrait-" + index, PLAYER_PORTRAIT).size(25, 25)
                            .playerPortrait(new UiPlayerPortrait(member.id(), member.name())).build());
                }
                row.add(text("name-" + index, member.name() + (member.organizer() ? " ★" : ""), 32, 2, WIDTH - 59, 11));
                boolean localVolume = window.nativeAudioChannel != null && member.id() != null
                        && !member.id().equals(player.getUniqueId());
                String route = window.labels.get(index);
                if (!route.isEmpty()) row.add(text("route-" + index, route, 32, 14, localVolume ? 86 : WIDTH - 59, 10));
                if (localVolume) row.add(UiNodes.node("voice-" + member.id(), VOICE_PARTICIPANT)
                        .at(122, 12).size(73, 14).text(member.name())
                        .tooltip(word(player, "Громкость только для тебя", "Volume on your client"))
                        .voiceParticipant(new UiVoiceParticipant(window.nativeAudioChannel, member.id())).build());
                roster.add(row.build());
            }
            root.add(UiNodes.node("call-roster", PANEL).size(WIDTH, height).add(roster.build()).build());
        }
        var controls = UiNodes.node("call-controls", ROW).at(8, height - 19).size(WIDTH - 16, 16);
        if (showMicrophone) {
            root.add(UiNodes.node("mic", BUTTON).at(8, height - 36).size(116, 15)
                    .text(room.microphoneEnabled() ? word(player, "Микрофон включён", "Call microphone on")
                            : word(player, "Микрофон выключен", "Call microphone off"))
                    .tooltip(word(player, "Передача голоса в этот звонок", "Voice transmission to this call"))
                    .action(action("mic")).build());
            if (window.nativeAudioChannel != null) {
                root.add(UiNodes.node("voice-devices", BUTTON).at(128, height - 36).size(82, 15)
                        .text(word(player, "Устройства", "Devices")).tooltip("bridge.voice-devices/1")
                        .action(action("voice-devices")).build());
            }
        }
        if (window.picker) controls.add(button("back", word(player, "Назад", "Back"), 64));
        else if (room.invited()) controls.add(
                UiNodes.node("accept", BUTTON).size(90, 15).buttonState(true)
                        .text(word(player, "Принять", "Accept")).action(action("accept")).build(),
                button("decline", word(player, "Отклонить", "Decline"), 90));
        else {
            if (room.group() && room.organizer()) controls.add(button("invite", word(player, "Пригласить", "Invite"), 69));
            controls.add(button("leave", word(player, "Выйти", "Leave"), 46));
            if (room.organizer()) controls.add(button("end", word(player, "Завершить", "End call"), 74));
        }
        int schema = showShare ? 37 : window.nativeAudioChannel != null ? 36
                : showVideo ? (window.canFloatVideo ? 35 : 34) : 33;
        return new UiDocument(PAGE, schema, root.add(controls.build()).build());
    }

    private UiDocument switchDocument(Player player) {
        var root = UiNodes.node("call-root", PANEL).size(WIDTH, 55)
                .text(word(player, "Переключение звонка", "Switch call")).tooltip(COMPACT_WINDOW)
                .presentation(messenger.presentation(player));
        root.add(text("switch-prompt", word(player, "Перейти в другой звонок?", "Switch to the other call?"), 8, 8, WIDTH - 16, 13),
                UiNodes.node("switch-controls", ROW).at(8, 29).size(WIDTH - 16, 16)
                        .add(button("switch-cancel", word(player, "Остаться", "Stay"), 78),
                                button("switch-confirm", word(player, "Перейти", "Switch"), 78)).build());
        return new UiDocument(PAGE, 33, root.build());
    }

    private UiDocument idleDocument(Player player, Window window) {
        var style = messenger.presentation(player);
        var handset = new UiCanvas.Mark("handset", UiCanvas.Shape.PATH, List.of(
                new UiCanvas.Point(.29, .15), new UiCanvas.Point(.17, .23), new UiCanvas.Point(.20, .41),
                new UiCanvas.Point(.36, .64), new UiCanvas.Point(.58, .81), new UiCanvas.Point(.76, .83),
                new UiCanvas.Point(.85, .70), new UiCanvas.Point(.69, .57), new UiCanvas.Point(.58, .66),
                new UiCanvas.Point(.39, .47), new UiCanvas.Point(.45, .35), new UiCanvas.Point(.29, .15)
        ), 0, .096, style.theme().interactive(), UiCanvas.Motion.STILL);
        var root = UiNodes.node("call-root", PANEL).size(IDLE_WIDTH, 60)
                .text(word(player, "Звонки", "Calls")).tooltip(COMPACT_WINDOW).presentation(style);
        root.add(
                UiNodes.node("call-icon", CANVAS).at(4, 0).size(15, 15)
                        .canvas(new UiCanvas.Scene(List.of(handset))).build(),
                text("call-headline", word(player, "Нет активного звонка", "No active call"), 24, 3, 111, 12),
                UiNodes.node("start-direct", BUTTON).at(4, 21).size(86, 17).buttonState(true)
                        .text(word(player, "Позвонить", "Call a player")).action(action("start-direct")).build(),
                UiNodes.node("group", BUTTON).at(96, 21).size(86, 17)
                        .text(word(player, "Создать группу", "Start group")).action(action("group")).build(),
                UiNodes.node("plasmo-groups", BUTTON).at(4, 41).size(178, 15)
                        .text(word(player, "Голосовые группы Plasmo", "Plasmo voice groups")).action(action("plasmo-groups")).build());
        if (!window.fromMessenger) root.add(UiNodes.node("chats", BUTTON).at(139, 0).size(43, 15)
                .text(word(player, "‹ Чаты", "‹ Chats")).action(action("chats")).build());
        return new UiDocument(PAGE, 33, root.build());
    }

    private UiDocument groupDocument(Player player, Window window) {
        var catalogue = window.catalogue;
        int height = 134;
        var root = UiNodes.node("call-root", PANEL).size(WIDTH, height)
                .text(word(player, "Группы Plasmo Voice", "Plasmo Voice groups"))
                .tooltip(COMPACT_WINDOW).presentation(messenger.presentation(player));
        var list = UiNodes.node("plasmo-list", SCROLL).at(8, 24).size(WIDTH - 16, 86);
        if (catalogue.rows().isEmpty()) {
            String label = switch (catalogue.status()) {
                case READY -> word(player, "Доступных групп нет", "No groups available");
                case OFFLINE -> word(player, "Нужны Plasmo Voice и pv-addon-groups", "Plasmo Voice and pv-addon-groups required");
                case COMMANDS_ONLY -> word(player, "Список доступен в /groups", "Browse groups with /groups");
            };
            list.add(text("plasmo-status", label, 0, 0, WIDTH - 16, 18));
        }
        for (var entry : catalogue.rows()) {
            String group = (entry.current() ? "✓ " : "") + Dev38MessengerLayout.limit(entry.label(), 26);
            String key = "plasmo-join-" + entry.id();
            list.add(UiNodes.node(key, BUTTON).size(WIDTH - 24, 16).text(group).tooltip(entry.label())
                    .enabled(!entry.current()).action(action("plasmo-join")).build());
        }
        root.add(list.build());
        var actions = UiNodes.node("plasmo-controls", ROW).at(8, height - 19).size(WIDTH - 16, 16)
                .add(button("plasmo-back", word(player, "Назад", "Back"), 53));
        if (catalogue.status() == PlasmoGroups.Status.COMMANDS_ONLY) {
            actions.add(button("plasmo-browse", word(player, "Открыть список", "Browse groups"), 108));
        } else if (catalogue.rows().stream().anyMatch(PlasmoGroups.Row::current)) {
            actions.add(button("plasmo-leave", word(player, "Выйти из группы", "Leave group"), 108));
        }
        return new UiDocument(PAGE, 33, root.add(actions.build()).build());
    }

    private static UiDocument.Node button(String id, String label, int width) {
        return UiNodes.node(id, BUTTON).size(width, 15).text(label).action(action(id)).build();
    }

    private static UiDocument.Node text(String id, String label, int x, int y, int width, int height) {
        return UiNodes.node(id, TEXT).at(x, y).size(width, height).text(label).build();
    }

    private static ActionId action(String id) { return Dev38Messenger.action("call/" + id); }
    private static String word(Player player, String ru, String en) { return player.locale().getLanguage().equals("ru") ? ru : en; }

    @Override public void close() {
        actions.close();
        closes.close();
        windows.forEach((id, window) -> owner.close(id, window.session));
        windows.clear();
    }
}

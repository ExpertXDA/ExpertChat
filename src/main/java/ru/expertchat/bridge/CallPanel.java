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
import ru.expertchat.voice.CallHistoryEntry;
import ru.expertchat.voice.CallService;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import static dev.expertbridge.api.UiDocument.Kind.*;

/** Projects the live call and invitation state into the Bridge UI. CallService owns every action. */
public final class CallPanel implements AutoCloseable {
    private static final ActionId PAGE = action("room");
    private static final int WIDTH = 218;
    private static final int IDLE_WIDTH = 186;
    private static final int CARD_HEIGHT = 42;
    private static final int GRID_GAP = 4;
    private static final String COMPACT_WINDOW = "bridge.window/flat/compact/1";
    private static final DateTimeFormatter CALL_DATE = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.systemDefault());
    private final CallService calls;
    private final Uis uis;
    private final Uis.Owner owner;
    private final Dev38Messenger messenger;
    private final Function<UUID, String> voiceRoute;
    private final BiConsumer<UUID, Consumer<List<CallHistoryEntry>>> history;
    private final Subscription actions;
    private final Subscription closes;
    private final Map<UUID, Window> windows = new HashMap<>();
    private final PlasmoGroups plasmoGroups = new PlasmoGroups();

    private static final class Window {
        UUID session;
        CallService.RoomView room;
        List<String> labels = List.of();
        List<Boolean> microphones = List.of();
        Set<UUID> speakers = Set.of();
        CallService.LinkState link;
        List<String> invitees = List.of();
        boolean picker;
        boolean fromMessenger;
        boolean viewingVideo;
        boolean canFloatVideo;
        boolean videoControls;
        boolean listening;
        PlasmoGroups.Catalogue catalogue;
        UUID videoChannel;
        UUID nativeAudioChannel;
        String pendingSwitch;
        String search = "";
        long seconds;
        boolean historyOpen, historyLoading, historyFailed;
        List<CallHistoryEntry> history = List.of();
    }

    public CallPanel(CallService calls, Uis uis, Uis.Owner owner, Dev38Messenger messenger,
                     Function<UUID, String> voiceRoute, BiConsumer<UUID, Consumer<List<CallHistoryEntry>>> history) {
        this.calls = calls;
        this.uis = uis;
        this.messenger = messenger;
        this.voiceRoute = voiceRoute;
        this.history = history;
        this.owner = owner;
        actions = owner.onAction(this::onAction);
        closes = owner.onClose(event -> windows.computeIfPresent(event.player(),
                (id, window) -> event.session().equals(window.session) ? null : window));
    }

    public boolean open(Player player) {
        if (!player.hasPermission("expertchat.call")) return false;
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
            if (player == null || !player.hasPermission("expertchat.call")) {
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
        long seconds = room.id() == null ? 0 : calls.connectedSeconds(player);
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
        var microphones = room.participants().stream().map(member -> calls.participantMicrophoneEnabled(player, member.id())).toList();
        var speakers = calls.activeSpeakers(player);
        var link = calls.linkState(player);
        boolean listening = calls.listeningEnabled(player);
        var oldCatalogue = window.catalogue;
        if (oldCatalogue != null) window.catalogue = plasmoGroups.catalogue(player);
        String previousSwitch = window.pendingSwitch;
        window.pendingSwitch = calls.pendingSwitch(player);
        boolean wasPicking = window.picker;
        if (window.picker && (room.invited() || room.id() != null && (!room.group() || !room.organizer()))) window.picker = false;
        var invitees = window.picker ? candidates(player, room, window.search) : List.<String>of();
        boolean changed = controlsChanged || audioChanged || videoChanged || seconds != window.seconds
                || !room.equals(window.room) || !labels.equals(window.labels)
                || listening != window.listening || !microphones.equals(window.microphones)
                || link != window.link || !speakers.equals(window.speakers)
                || !invitees.equals(window.invitees) || wasPicking != window.picker
                || !Objects.equals(oldCatalogue, window.catalogue) || !Objects.equals(previousSwitch, window.pendingSwitch);
        window.room = room;
        window.seconds = seconds;
        window.labels = labels;
        window.microphones = microphones;
        window.speakers = speakers;
        window.link = link;
        window.listening = listening;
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
            case "history" -> { openHistory(player, window); return; }
            case "history-back" -> window.historyOpen = false;
            case "minimize" -> { owner.close(event.player(), window.session); return; }
            case "mic" -> command(player, "mic");
            case "listen" -> {
                if (!calls.listening(player, !window.listening)) {
                    player.sendMessage(word(player, "Не удалось переключить звук звонка.", "Could not toggle call audio."));
                }
            }
            case "voice-devices" -> player.sendMessage(word(player, "Открой настройки аудио ExpertBridge в меню клиента.",
                    "Open audio settings in the ExpertBridge client menu."));
            case "watch" -> { if (!window.picker && window.videoChannel != null) window.viewingVideo = !window.viewingVideo; }
            case "accept" -> command(player, "accept");
            case "decline" -> command(player, "decline");
            case "cancel" -> command(player, "cancel");
            case "leave" -> command(player, "leave");
            case "end" -> command(player, "end");
            case "start-direct" -> { if (current.id() == null) { window.picker = true; window.search = ""; } }
            case "invite" -> { if (current.group() && current.organizer()) { window.picker = true; window.search = ""; } }
            case "back" -> { window.picker = false; window.search = ""; }
            case "find" -> window.search = Dev38MessengerLayout.limit(event.value().strip(), 32);
            default -> {
                if (window.historyOpen && event.key().startsWith("redial-")) {
                    window.history.stream().filter(entry -> event.key().equals("redial-" + entry.id())).findFirst()
                            .map(entry -> historicalPeer(player, entry)).map(Bukkit::getPlayer)
                            .filter(player::canSee).ifPresent(target -> command(player, "player " + target.getName()));
                    window.historyOpen = false;
                    refreshView(player, window);
                    update(player, window);
                    return;
                }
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
        if (window.historyOpen) return historyDocument(player, window);
        if (window.catalogue != null) return groupDocument(player, window);
        var room = window.room;
        if (room.id() == null && (room.invited() || room.outgoing())) return ringingDocument(player, window);
        if (room.id() == null && !room.invited() && !window.picker) return idleDocument(player, window);
        int members = room.participants().size();
        int columns = room.group() && members > 1 ? 2 : 1;
        int rows = Math.ceilDiv(members, columns);
        int bodyHeight = Math.clamp(rows * (CARD_HEIGHT + GRID_GAP) - GRID_GAP, 8, 3 * CARD_HEIGHT + 2 * GRID_GAP);
        if (window.picker) {
            int eligible = window.search.isEmpty() ? window.invitees.size() : candidates(player, room, "").size();
            bodyHeight = Math.clamp(23 + eligible * 19, 42, 90);
        }
        boolean showVideo = !window.picker && window.viewingVideo && window.videoChannel != null;
        if (showVideo) bodyHeight = Math.min(bodyHeight, CARD_HEIGHT + GRID_GAP);
        boolean showShare = !window.picker && window.videoControls;
        boolean showMicrophone = room.id() != null && !window.picker;
        int clockHeight = showMicrophone ? 12 : 0;
        int height = bodyHeight + 44 + clockHeight + (showVideo ? 96 : 0) + (showShare ? 18 : 0) + (showMicrophone ? 17 : 0);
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
        if (showMicrophone) root.add(text("call-duration", window.link == CallService.LinkState.CONNECTED
                ? duration(window.seconds) : linkLabel(player, window.link), 8, 20, 82, 10));
        if (!window.fromMessenger) root.add(UiNodes.node("chats", BUTTON)
                .at(WIDTH - 67, 5).size(59, 14).text(word(player, "Чаты", "Chats")).action(action("chats")).build());
        if (canWatch) {
            root.add(UiNodes.node("watch", BUTTON).at(watchLeft, 5).size(46, 14)
                    .text(window.viewingVideo ? word(player, "Скрыть", "Hide") : word(player, "Видео", "Video"))
                    .action(action("watch")).build());
        }
        if (showVideo) {
            root.add(UiNodes.node("call-video", LIVE_VIDEO).at(8, bodyHeight + 24 + clockHeight).size(WIDTH - 16, 92)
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
        } else if (room.id() != null) root.add(roster(player, window, columns, bodyHeight, 22 + clockHeight));
        var controls = UiNodes.node("call-controls", ROW).at(8, height - 19).size(WIDTH - 16, 16);
        if (showMicrophone) {
            if (room.group() && room.organizer()) root.add(UiNodes.node("invite", BUTTON).at(92, 18).size(76, 14)
                    .text(word(player, "Пригласить", "Invite")).action(action("invite")).build());
            int audioWidth = window.nativeAudioChannel != null ? 68 : 98;
            root.add(UiNodes.node("mic", BUTTON).at(8, height - 36).size(audioWidth, 15)
                    .text(room.microphoneEnabled() ? word(player, "Микр. вкл.", "Mic on") : word(player, "Микр. выкл.", "Mic off"))
                    .tooltip(word(player, "Передача голоса в этот звонок", "Voice transmission to this call"))
                    .action(action("mic")).build());
            root.add(UiNodes.node("listen", BUTTON).at(12 + audioWidth, height - 36).size(audioWidth, 15)
                    .text(window.listening ? word(player, "Звук вкл.", "Sound on") : word(player, "Звук выкл.", "Sound off"))
                    .tooltip(word(player, "Входящий звук звонка", "Incoming call audio"))
                    .action(action("listen")).build());
            if (window.nativeAudioChannel != null) {
                root.add(UiNodes.node("voice-devices", BUTTON).at(16 + audioWidth * 2, height - 36).size(58, 15)
                        .text(word(player, "Аудио", "Devices")).tooltip("bridge.voice-devices/1")
                        .action(action("voice-devices")).build());
            }
        }
        if (window.picker) controls.add(button("back", word(player, "Назад", "Back"), 64));
        else if (room.invited()) controls.add(
                UiNodes.node("accept", BUTTON).size(90, 15).buttonState(true)
                        .text(word(player, "Принять", "Accept")).action(action("accept")).build(),
                button("decline", word(player, "Отклонить", "Decline"), 90));
        else {
            controls.add(button("minimize", word(player, "Свернуть", "Minimize"), 64));
            controls.add(button("leave", word(player, "Выйти", "Leave"), 54));
            if (room.organizer()) controls.add(button("end", word(player, "Завершить", "End call"), 70));
        }
        int schema = showShare ? 37 : window.nativeAudioChannel != null ? 36
                : showVideo ? (window.canFloatVideo ? 35 : 34) : 33;
        return AuroraTheme.window(PAGE, schema, root.add(controls.build()).build());
    }

    private UiDocument.Node roster(Player viewer, Window window, int columns, int height, int top) {
        int width = WIDTH - 16;
        int cardWidth = (width - 6 - (columns - 1) * GRID_GAP) / columns;
        var grid = UiNodes.node("roster", SCROLL).size(width, height);
        var members = window.room.participants();
        for (int index = 0; index < members.size(); index += columns) {
            var row = UiNodes.node("participant-row-" + index / columns, ROW).size(width - 6, CARD_HEIGHT);
            for (int cell = index; cell < Math.min(index + columns, members.size()); cell++) {
                row.add(participantCard(viewer, window, members.get(cell), cell, cardWidth));
            }
            grid.add(row.build());
        }
        return UiNodes.node("call-roster", PANEL).at(8, top).size(width, height).add(grid.build()).build();
    }

    private UiDocument.Node participantCard(Player viewer, Window window, CallService.Participant member, int index, int width) {
        UUID id = member.id();
        var card = UiNodes.node("participant-" + id, PANEL).size(width, CARD_HEIGHT);
        if (window.speakers.contains(id)) {
            int color = messenger.presentation(viewer).theme().success();
            var outline = new UiCanvas.Mark("speaking", UiCanvas.Shape.PATH, List.of(
                    new UiCanvas.Point(.02, .04), new UiCanvas.Point(.98, .04), new UiCanvas.Point(.98, .96),
                    new UiCanvas.Point(.02, .96), new UiCanvas.Point(.02, .04)), 0, .032, color, UiCanvas.Motion.STILL);
            card.add(UiNodes.node("speaking-" + id, CANVAS).size(width, CARD_HEIGHT)
                    .canvas(new UiCanvas.Scene(List.of(outline))).build());
        }
        if (member.name().matches("[A-Za-z0-9_]{1,16}")) {
            card.add(UiNodes.node("portrait-" + id, PLAYER_PORTRAIT).at(4, 4).size(20, 20)
                    .playerPortrait(new UiPlayerPortrait(id, member.name())).build());
        }
        String display = member.name() + (member.organizer() ? " ★" : "");
        card.add(UiNodes.node("name-" + id, TEXT).at(29, 4).size(width - 33, 11).text(display).tooltip(display).build());
        String status = window.speakers.contains(id) ? word(viewer, "Говорит", "Speaking")
                : window.microphones.get(index) ? word(viewer, "Микр. вкл.", "Mic on") : word(viewer, "Микр. выкл.", "Mic off");
        card.add(text("mic-" + id, status, 29, 15, width - 33, 10));
        boolean localVolume = window.nativeAudioChannel != null && !id.equals(viewer.getUniqueId());
        if (localVolume) {
            card.add(UiNodes.node("voice-" + id, VOICE_PARTICIPANT).at(4, 26).size(width - 8, 14).text(member.name())
                    .tooltip(word(viewer, "Локальная громкость · 0% отключает звук", "Local volume · 0% mutes this player"))
                    .voiceParticipant(new UiVoiceParticipant(window.nativeAudioChannel, id)).build());
        } else {
            String route = window.labels.get(index);
            if (!route.isEmpty()) card.add(text("route-" + id, route, 5, 28, width - 10, 10));
        }
        return card.build();
    }

    private UiDocument ringingDocument(Player player, Window window) {
        var room = window.room;
        var style = messenger.presentation(player);
        var root = UiNodes.node("call-root", PANEL).size(WIDTH, 99).tooltip(COMPACT_WINDOW)
                .text(room.outgoing() ? word(player, "Исходящий звонок", "Outgoing call") : word(player, "Входящий звонок", "Incoming call"))
                .presentation(style);
        var motion = style.reducedMotion() ? UiCanvas.Motion.STILL : new UiCanvas.Motion(List.of(
                new UiCanvas.Frame(0, 0, 0, .88, .6), new UiCanvas.Frame(800, 0, 0, 1, 1),
                new UiCanvas.Frame(1600, 0, 0, .88, .6)), true);
        var ring = new UiCanvas.Mark("ring", UiCanvas.Shape.RING, List.of(new UiCanvas.Point(.5, .5)),
                .44, .035, style.theme().interactive(), motion);
        root.add(UiNodes.node("ringing-animation", CANVAS).at(12, 12).size(52, 52).canvas(new UiCanvas.Scene(List.of(ring))).build());
        if (room.ringingPeer() != null && room.inviter().matches("[A-Za-z0-9_]{1,16}")
                && uis.capabilities(player.getUniqueId()).map(peer -> peer.components()
                        .getOrDefault(UiDocument.Surface.WINDOW, Set.of()).contains(PLAYER_PORTRAIT)).orElse(false)) {
            root.add(UiNodes.node("ringing-player", PLAYER_PORTRAIT).at(23, 23).size(30, 30)
                    .playerPortrait(new UiPlayerPortrait(room.ringingPeer(), room.inviter())).build());
        }
        root.add(text("ringing-name", room.inviter(), 74, 22, WIDTH - 82, 12));
        String state = room.outgoing() ? word(player, "Ожидаем ответа", "Waiting for an answer")
                : room.group() ? word(player, "Групповой звонок", "Group call") : word(player, "Личный звонок", "Direct call");
        root.add(text("ringing-state", state, 74, 40, WIDTH - 82, 12));
        var controls = UiNodes.node("ringing-controls", ROW).at(12, 73).size(WIDTH - 24, 18);
        if (room.outgoing()) controls.add(button("cancel", word(player, "Отменить", "Cancel"), 92));
        else controls.add(UiNodes.node("accept", BUTTON).size(92, 18).buttonState(true)
                        .text(word(player, "Принять", "Accept")).action(action("accept")).build(),
                button("decline", word(player, "Отклонить", "Decline"), 92));
        return AuroraTheme.window(PAGE, 33, root.add(controls.build()).build());
    }

    private void openHistory(Player player, Window window) {
        window.historyOpen = true;
        window.historyLoading = true;
        window.historyFailed = false;
        window.history = List.of();
        update(player, window);
        UUID viewer = player.getUniqueId();
        history.accept(viewer, records -> {
            if (windows.get(viewer) != window || !window.historyOpen || !player.isOnline()) return;
            window.history = records == null ? List.of() : records;
            window.historyFailed = records == null;
            window.historyLoading = false;
            update(player, window);
        });
    }

    private UiDocument historyDocument(Player player, Window window) {
        var root = UiNodes.node("call-root", PANEL).size(WIDTH, 132).tooltip(COMPACT_WINDOW)
                .text(word(player, "История звонков", "Call history")).presentation(messenger.presentation(player));
        var list = UiNodes.node("history-list", SCROLL).at(8, 4).size(WIDTH - 16, 101);
        if (window.history.isEmpty()) list.add(text("history-state", window.historyLoading ? word(player, "Загрузка…", "Loading…")
                : window.historyFailed ? word(player, "История недоступна", "Call history unavailable")
                : word(player, "Звонков пока нет", "No calls yet"), 0, 0, WIDTH - 16, 15));
        for (var entry : window.history) {
            UUID peer = historicalPeer(player, entry);
            Player online = peer == null ? null : Bukkit.getPlayer(peer);
            boolean redial = online != null && player.canSee(online);
            String name = redial ? online.getName() : word(player, "Личный звонок", "Direct call");
            if (entry.kind() == CallHistoryEntry.Kind.GROUP) name = word(player, "Групповой звонок", "Group call");
            var row = UiNodes.node("call-" + entry.id(), PANEL).size(WIDTH - 22, 30);
            row.add(text("call-name-" + entry.id(), name, 1, 1, WIDTH - 86, 11));
            String detail = CALL_DATE.format(entry.startedAt()) + " · " + duration(Math.max(0,
                    Duration.between(entry.startedAt(), entry.endedAt()).toSeconds())) + " · " + outcome(player, entry.outcome());
            row.add(text("call-status-" + entry.id(), detail, 1, 15, WIDTH - 24, 11));
            if (redial) row.add(UiNodes.node("redial-" + entry.id(), BUTTON).at(WIDTH - 92, 0).size(67, 14)
                    .text(word(player, "Повторить", "Call again")).action(action("redial")).build());
            list.add(row.build());
        }
        root.add(list.build(), UiNodes.node("history-back", BUTTON).at(8, 109).size(68, 16)
                .text(word(player, "Назад", "Back")).action(action("history-back")).build());
        return AuroraTheme.window(PAGE, 33, root.build());
    }

    private static UUID historicalPeer(Player player, CallHistoryEntry entry) {
        if (entry.kind() != CallHistoryEntry.Kind.PERSONAL) return null;
        UUID viewer = player.getUniqueId();
        if (!viewer.equals(entry.organizer())) return entry.organizer();
        if (entry.invitee() != null) return entry.invitee();
        return entry.participants().stream().filter(member -> !viewer.equals(member)).findFirst().orElse(null);
    }

    private static String outcome(Player player, CallHistoryEntry.Outcome value) {
        return switch (value) {
            case COMPLETED -> word(player, "Завершён", "Completed");
            case MISSED -> word(player, "Пропущен", "Missed");
            case DECLINED -> word(player, "Отклонён", "Declined");
            case CANCELLED -> word(player, "Отменён", "Cancelled");
            case DISCONNECTED -> word(player, "Связь потеряна", "Disconnected");
            case FAILED -> word(player, "Ошибка соединения", "Connection failed");
        };
    }

    private static String duration(long seconds) { return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60); }

    private UiDocument switchDocument(Player player) {
        var root = UiNodes.node("call-root", PANEL).size(WIDTH, 55)
                .text(word(player, "Переключение звонка", "Switch call")).tooltip(COMPACT_WINDOW)
                .presentation(messenger.presentation(player));
        root.add(text("switch-prompt", word(player, "Перейти в другой звонок?", "Switch to the other call?"), 8, 8, WIDTH - 16, 13),
                UiNodes.node("switch-controls", ROW).at(8, 29).size(WIDTH - 16, 16)
                        .add(button("switch-cancel", word(player, "Остаться", "Stay"), 78),
                                button("switch-confirm", word(player, "Перейти", "Switch"), 78)).build());
        return AuroraTheme.window(PAGE, 33, root.build());
    }

    private UiDocument idleDocument(Player player, Window window) {
        var style = messenger.presentation(player);
        var handset = new UiCanvas.Mark("handset", UiCanvas.Shape.PATH, List.of(
                new UiCanvas.Point(.29, .15), new UiCanvas.Point(.17, .23), new UiCanvas.Point(.20, .41),
                new UiCanvas.Point(.36, .64), new UiCanvas.Point(.58, .81), new UiCanvas.Point(.76, .83),
                new UiCanvas.Point(.85, .70), new UiCanvas.Point(.69, .57), new UiCanvas.Point(.58, .66),
                new UiCanvas.Point(.39, .47), new UiCanvas.Point(.45, .35), new UiCanvas.Point(.29, .15)
        ), 0, .096, style.theme().interactive(), UiCanvas.Motion.STILL);
        var root = UiNodes.node("call-root", PANEL).size(IDLE_WIDTH, 80)
                .text(word(player, "Звонки", "Calls")).tooltip(COMPACT_WINDOW).presentation(style);
        root.add(
                UiNodes.node("call-icon", CANVAS).at(4, 0).size(15, 15)
                        .canvas(new UiCanvas.Scene(List.of(handset))).build(),
                text("call-headline", linkLabel(player, window.link), 24, 3, 111, 12),
                UiNodes.node("start-direct", BUTTON).at(4, 21).size(86, 17).buttonState(true)
                        .enabled(window.link != CallService.LinkState.UNAVAILABLE)
                        .text(word(player, "Позвонить", "Call a player")).action(action("start-direct")).build(),
                UiNodes.node("group", BUTTON).at(96, 21).size(86, 17)
                        .enabled(window.link != CallService.LinkState.UNAVAILABLE)
                        .text(word(player, "Создать группу", "Start group")).action(action("group")).build(),
                UiNodes.node("plasmo-groups", BUTTON).at(4, 41).size(178, 15)
                        .text(word(player, "Голосовые группы Plasmo", "Plasmo voice groups")).action(action("plasmo-groups")).build(),
                UiNodes.node("history", BUTTON).at(4, 61).size(178, 15)
                        .text(word(player, "История звонков", "Call history")).action(action("history")).build());
        if (!window.fromMessenger) root.add(UiNodes.node("chats", BUTTON).at(139, 0).size(43, 15)
                .text(word(player, "‹ Чаты", "‹ Chats")).action(action("chats")).build());
        return AuroraTheme.window(PAGE, 33, root.build());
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
        return AuroraTheme.window(PAGE, 33, root.add(actions.build()).build());
    }

    private static UiDocument.Node button(String id, String label, int width) {
        return UiNodes.node(id, BUTTON).size(width, 15).text(label).action(action(id)).build();
    }

    private static UiDocument.Node text(String id, String label, int x, int y, int width, int height) {
        return UiNodes.node(id, TEXT).at(x, y).size(width, height).text(label).build();
    }

    private static ActionId action(String id) { return Dev38Messenger.action("call/" + id); }
    private static String word(Player player, String ru, String en) { return player.locale().getLanguage().equals("ru") ? ru : en; }

    public static String linkLabel(Player player, CallService.LinkState link) {
        return switch (link) {
            case CONNECTING -> word(player, "Подключение…", "Connecting…");
            case CONNECTED -> word(player, "Подключено", "Connected");
            case RECONNECTING -> word(player, "Восстанавливаем…", "Reconnecting…");
            case LOST -> word(player, "Связь потеряна", "Connection lost");
            case UNAVAILABLE -> word(player, "Сервис недоступен", "Voice unavailable");
            case IDLE -> word(player, "Нет активного звонка", "No active call");
        };
    }

    @Override public void close() {
        actions.close();
        closes.close();
        windows.forEach((id, window) -> owner.close(id, window.session));
        windows.clear();
    }
}

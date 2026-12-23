package ru.expertchat;

import dev.expertbridge.api.ActionId;
import dev.expertbridge.api.UiDocument;
import dev.expertbridge.api.UiHudPlacement;
import dev.expertbridge.api.UiNodes;
import dev.expertbridge.api.UiPresentation;
import dev.expertbridge.api.UiVoiceRoster;
import dev.expertbridge.api.Uis;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import ru.expertchat.bridge.Dev38Messenger;
import ru.expertchat.bridge.CallPanel;
import ru.expertchat.bridge.AuroraHudLayout;
import ru.expertchat.voice.CallService;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class AuroraHud implements AutoCloseable {
    private static final ActionId CHAT = new ActionId(Dev38Messenger.NAMESPACE + ":compact-hud");
    private static final ActionId CALL = new ActionId(Dev38Messenger.NAMESPACE + ":call-hud");
    private static final int WIDTH = 184;
    private static final int LINE_HEIGHT = 12;
    private static final int ROWS = 4;
    private static final long TEXT_MILLIS = 9_000;

    private record Line(UUID id, String text, long expires) {}
    private record CallState(UUID room, long seconds, boolean mic, boolean listening, int users, UiHudPlacement.Anchor anchor,
                             CallService.LinkState link, String speaker, ChatModel.Preferences preferences) {}
    private final Map<UUID, ArrayDeque<Line>> messages = new HashMap<>();
    private final Map<UUID, ChatModel.Preferences> displayedPreferences = new HashMap<>();
    private final Set<UUID> dirty = new HashSet<>();
    private final Map<UUID, CallState> activeCalls = new HashMap<>();
    private final Map<UUID, UiDocument> rosters = new HashMap<>();
    private final ChatService chat;
    private final CallService calls;
    private final Dev38Messenger messenger;
    private final Uis uis;
    private final Uis.Owner owner;

    AuroraHud(ChatService chat, CallService calls, Dev38Messenger messenger, Uis uis, Uis.Owner owner) {
        this.chat = chat;
        this.calls = calls;
        this.messenger = messenger;
        this.uis = uis;
        this.owner = owner;
    }

    void add(Player player, ChatModel.Message message) {
        UUID viewer = player.getUniqueId();
        if (!chat.loaded(player) || !chat.preferences(player).on("compacthud", false) || !supported(viewer)) return;
        var lines = messages.computeIfAbsent(viewer, ignored -> new ArrayDeque<>(ROWS));
        lines.removeIf(line -> line.id().equals(message.id()));
        if (lines.size() == ROWS) lines.removeFirst();
        String text = message.direct() && !chat.preferences(player).on("noticepreview", true)
                ? word(player, "Личное сообщение", "Direct message") : message.text();
        if (!message.authorName().isBlank()) text = message.authorName() + " · " + text;
        lines.addLast(new Line(message.id(), singleLine(text), System.currentTimeMillis() + TEXT_MILLIS));
        dirty.add(viewer);
    }

    void removed(UUID viewer, UUID delivery) {
        var lines = messages.get(viewer);
        if (lines != null && lines.removeIf(line -> line.id().equals(delivery))) dirty.add(viewer);
    }

    void clear(UUID viewer) {
        if (messages.remove(viewer) != null) owner.removeHud(viewer, CHAT);
        removeCall(viewer);
        dirty.remove(viewer);
        displayedPreferences.remove(viewer);
    }

    void tick() {
        long now = System.currentTimeMillis();
        for (var entry : messages.entrySet()) {
            UUID id = entry.getKey();
            var player = Bukkit.getPlayer(id);
            if (entry.getValue().removeIf(line -> line.expires() <= now) || player == null
                    || chat.preferences(player) != displayedPreferences.get(id)) dirty.add(id);
        }
        for (UUID id : List.copyOf(dirty)) {
            var player = Bukkit.getPlayer(id);
            var lines = messages.get(id);
            if (player == null || lines == null || lines.isEmpty() || !chat.preferences(player).on("compacthud", false)
                    || !supported(id)) {
                messages.remove(id);
                displayedPreferences.remove(id);
                owner.removeHud(id, CHAT);
            } else {
                var preferences = chat.preferences(player);
                String channel = chat.selected(player).label();
                var entries = lines.stream().map(Line::text).toList();
                var anchor = switch (preferences.get("hudanchor", "TOP_LEFT")) {
                    case "TOP_RIGHT" -> UiHudPlacement.Anchor.TOP_RIGHT;
                    case "BOTTOM_RIGHT" -> UiHudPlacement.Anchor.BOTTOM_RIGHT;
                    default -> UiHudPlacement.Anchor.TOP_LEFT;
                };
                if (owner.hud(id, document(player, CHAT, anchor, 18, WIDTH, channel, entries)))
                    displayedPreferences.put(id, preferences);
            }
        }
        dirty.clear();
    }

    void tickCalls() {
        var connected = calls.connectedViewers();
        for (UUID id : List.copyOf(activeCalls.keySet())) if (!connected.contains(id)) removeCall(id);
        for (UUID id : List.copyOf(rosters.keySet())) if (!connected.contains(id)) removeCall(id);
        for (UUID id : connected) updateCall(id);
    }

    private static UiVoiceRoster.State audioState(boolean enabled) {
        return enabled ? UiVoiceRoster.State.ENABLED : UiVoiceRoster.State.DISABLED;
    }

    private void removeCall(UUID id) {
        boolean removed = activeCalls.remove(id) != null;
        if (rosters.remove(id) != null || removed) owner.removeHud(id, CALL);
    }

    private void updateCall(UUID id) {
        Player player = Bukkit.getPlayer(id);
        if (player == null || !chat.preferences(player).on("callhud", true) || !supported(id)) {
            removeCall(id);
            return;
        }
        var room = calls.room(player);
        if (room.id() == null) {
            removeCall(id);
            return;
        }
        boolean compact = uis.capabilities(id).filter(peer -> peer.schema() >= UiVoiceRoster.SCHEMA).isPresent();
        if (compact) {
            if (calls.linkState(player) == CallService.LinkState.CONNECTED) updateRoster(player, room);
            else removeCall(id);
            return;
        }
        var active = calls.activeSpeakers(player);
        String speaker = active.isEmpty() ? "" : room.participants().stream()
                .filter(member -> active.contains(member.id())).map(CallService.Participant::name).findFirst().orElse("");
        var preferences = chat.preferences(player);
        var anchor = switch (preferences.get("callhudanchor", "TOP_RIGHT")) {
            case "TOP_LEFT" -> UiHudPlacement.Anchor.TOP_LEFT;
            case "BOTTOM_RIGHT" -> UiHudPlacement.Anchor.BOTTOM_RIGHT;
            default -> UiHudPlacement.Anchor.TOP_RIGHT;
        };
        var next = new CallState(room.id(), calls.connectedSeconds(player), room.microphoneEnabled(), calls.listeningEnabled(player),
                room.participants().size(), anchor, calls.linkState(player), speaker, preferences);
        if (next.equals(activeCalls.get(id))) return;
        String status = next.mic() ? word(player, "Микрофон включён", "Microphone on")
                : word(player, "Микрофон выключен", "Microphone off");
        String sound = next.listening() ? word(player, "Звук включён", "Sound on") : word(player, "Звук выключен", "Sound off");
        String time = String.format(Locale.ROOT, "%d:%02d", next.seconds() / 60, next.seconds() % 60);
        String title = word(player, "Звонок", "Call") + " · " + time + " · " + next.users();
        List<String> lines = next.link() != CallService.LinkState.CONNECTED
                ? List.of(CallPanel.linkLabel(player, next.link()), status, sound)
                : next.speaker().isEmpty() ? List.of(status, sound) : List.of(status, sound,
                        word(player, "Говорит ", "Speaking: ") + next.speaker());
        if (owner.hud(id, document(player, CALL, next.anchor(), 25, 144, title, lines))) {
            activeCalls.put(id, next);
        }
    }

    private void updateRoster(Player player, CallService.RoomView room) {
        UUID id = player.getUniqueId();
        var prefs = chat.preferences(player);
        var active = calls.activeSpeakers(player);
        var ownAudio = calls.effectiveAudioInRoom(player, id);
        var participants = room.participants().stream().limit(64).map(member -> {
            var audio = id.equals(member.id()) ? ownAudio : calls.effectiveAudioInRoom(player, member.id());
            boolean transmitting = audio != null && audio.publish();
            return new UiVoiceRoster.Member(member.id(), member.name(), transmitting,
                    transmitting && active.contains(member.id()));
        }).toList();
        if (participants.isEmpty()) {
            removeCall(id);
            return;
        }
        var style = messenger.presentation(player);
        int alpha = switch (prefs.get("hudopacity", "")) {
            case "60" -> 153;
            case "80" -> 204;
            case "100" -> 255;
            default -> 234;
        };
        var theme = new UiPresentation.Theme((alpha << 24) | 0x151d2c, 0xff202738, 0xff293348, 0xff40516e,
                0xffe9edf7, 0xffa3afc4, 0xff75b7f5, 0xffb3a6ee, 0xff68d6f0, 0xfff27c9a, 0xff57e8a1);
        var presentation = new UiPresentation(theme, style.reducedMotion(), false, 0, 0, null, null, style.appearance());
        var roster = new UiVoiceRoster(room.id(), calls.connectedSeconds(player),
                ownAudio == null ? UiVoiceRoster.State.UNKNOWN : audioState(ownAudio.publish()),
                ownAudio == null ? UiVoiceRoster.State.UNKNOWN : audioState(ownAudio.receive()), participants, presentation);
        var anchor = switch (prefs.get("callhudanchor", "TOP_LEFT")) {
            case "TOP_RIGHT" -> UiHudPlacement.Anchor.TOP_RIGHT;
            case "BOTTOM_RIGHT" -> UiHudPlacement.Anchor.BOTTOM_RIGHT;
            default -> UiHudPlacement.Anchor.TOP_LEFT;
        };
        int width = 190, height = roster.height(256);
        var position = AuroraHudLayout.parse(prefs.get(AuroraHudLayout.PREFERENCE, "")).map(AuroraHudLayout::call)
                .map(point -> new UiHudPlacement.Position(point.x(), point.y())).orElse(null);
        var document = new UiDocument(CALL, UiVoiceRoster.SCHEMA,
                UiNodes.node("voice-roster", UiDocument.Kind.PANEL).size(width, height).voiceRoster(roster).build(),
                UiDocument.Surface.HUD, new UiHudPlacement(anchor, 25, width, height, 8, position));
        if (!document.equals(rosters.get(id)) && owner.hud(id, document)) {
            rosters.put(id, document);
            activeCalls.remove(id);
        }
    }

    private UiDocument document(Player player, ActionId template, UiHudPlacement.Anchor anchor, int priority,
                                int width, String title, List<String> lines) {
        var preferences = chat.preferences(player);
        int alpha = switch (preferences.get("hudopacity", "80")) {
            case "60" -> 153;
            case "100" -> 255;
            default -> 204;
        };
        var ui = messenger.presentation(player);
        var base = ui.theme();
        var theme = new UiPresentation.Theme((base.background() & 0xFFFFFF) | (alpha << 24), base.panel(),
                base.elevated(), base.border(), base.text(), base.muted(), base.interactive(), base.selected(),
                base.arcane(), base.error(), base.success());
        var style = new UiPresentation(theme, ui.reducedMotion(), false, 0, 0, null, null, ui.appearance());
        int height = 23 + lines.size() * LINE_HEIGHT;
        var panel = UiNodes.node("hud", UiDocument.Kind.PANEL).size(width, height).presentation(style)
                .add(UiNodes.node("heading", UiDocument.Kind.TEXT).at(8, 6).size(width - 16, 10).text(singleLine(title)).build());
        for (int i = 0; i < lines.size(); i++) {
            panel.add(UiNodes.node("line-" + i, UiDocument.Kind.TEXT).at(8, 18 + i * LINE_HEIGHT)
                    .size(width - 16, 11).text(lines.get(i)).build());
        }
        int schema = UiPresentation.APPEARANCE_SCHEMA;
        var placement = new UiHudPlacement(anchor, priority, width, height, 8);
        if (uis.capabilities(player.getUniqueId()).filter(peer -> peer.schema() >= UiHudPlacement.POSITION_SCHEMA).isPresent()) {
            var layout = AuroraHudLayout.parse(preferences.get(AuroraHudLayout.PREFERENCE, "")).orElse(null);
            if (layout != null) {
                var point = template.equals(CHAT) ? layout.chat() : layout.call();
                placement = new UiHudPlacement(anchor, priority, width, height, 8, new UiHudPlacement.Position(point.x(), point.y()));
                schema = UiHudPlacement.POSITION_SCHEMA;
            }
        }
        return new UiDocument(template, schema, panel.build(), UiDocument.Surface.HUD, placement);
    }

    private boolean supported(UUID id) {
        return uis.capabilities(id).filter(peer -> peer.schema() >= UiPresentation.APPEARANCE_SCHEMA
                && peer.components().getOrDefault(UiDocument.Surface.HUD, Set.of()).contains(UiDocument.Kind.PANEL)).isPresent();
    }

    private static String singleLine(String value) {
        String result = value.replace('\n', ' ').replace('\r', ' ').strip();
        return result.codePointCount(0, result.length()) <= 96 ? result : result.substring(0, result.offsetByCodePoints(0, 95)) + "…";
    }

    private static String word(Player player, String ru, String en) {
        return player.locale().getLanguage().equals("ru") ? ru : en;
    }

    @Override public void close() {
        Set<UUID> displayed = new HashSet<>(activeCalls.keySet());
        displayed.addAll(rosters.keySet());
        displayed.addAll(messages.keySet());
        displayed.forEach(this::clear);
    }
}

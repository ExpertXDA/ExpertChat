package ru.expertchat.music;

import dev.expertbridge.api.ActionId;
import dev.expertbridge.api.UiDocument;
import dev.expertbridge.api.UiNodes;
import dev.expertbridge.api.UiPresentation;
import dev.expertbridge.api.Uis;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;

import static dev.expertbridge.api.UiDocument.Kind.*;

final class MusicPlayerPanel implements AutoCloseable {
    private static final ActionId PAGE = action("player");
    private static final int WIDTH = 224;
    private final MusicDiscs music;
    private final Uis uis;
    private final Uis.Owner owner;
    private final Function<Player, UiPresentation> presentation;
    private final Map<UUID, Window> windows = new HashMap<>();

    private record Window(UUID session, Block block, MusicDiscs.View view) { }

    MusicPlayerPanel(MusicDiscs music, Uis uis, Function<Player, UiPresentation> presentation) {
        this.music = music;
        this.uis = uis;
        this.presentation = presentation;
        owner = uis.register("expertchatmusic");
        owner.onAction(this::onAction);
        owner.onClose(event -> windows.computeIfPresent(event.player(),
                (id, window) -> window.session().equals(event.session()) ? null : window));
    }

    boolean open(Player player, Block block) {
        var id = player.getUniqueId();
        if (windows.containsKey(id)) return true;
        var view = music.view(player, block);
        var capabilities = uis.capabilities(id);
        if (view == null || capabilities.isEmpty()) return false;
        var document = document(player, view);
        if (!capabilities.get().supports(document)) return false;
        try {
            var session = owner.open(id, document);
            windows.put(id, new Window(session, block, view));
            return true;
        } catch (IllegalStateException unavailable) {
            return false;
        }
    }

    void refresh() {
        for (var id : List.copyOf(windows.keySet())) {
            var window = windows.get(id);
            var player = Bukkit.getPlayer(id);
            if (window != null) refresh(id, player, window);
        }
    }

    private void refresh(UUID id, Player player, Window window) {
        var view = player == null ? null : music.view(player, window.block());
        if (view == null) {
            windows.remove(id, window);
            owner.close(id, window.session());
            return;
        }
        if (!view.equals(window.view())) {
            if (owner.updateLive(id, window.session(), document(player, view)))
                windows.put(id, new Window(window.session(), window.block(), view));
            else {
                windows.remove(id, window);
                owner.close(id, window.session());
            }
        }
    }

    private void onAction(Uis.Action event) {
        var window = windows.get(event.player());
        var player = Bukkit.getPlayer(event.player());
        if (window == null || player == null || !PAGE.equals(event.template()) || !window.session().equals(event.session())) return;
        music.control(player, window.block(), event.key());
        refresh(event.player(), player, window);
    }

    private UiDocument document(Player player, MusicDiscs.View view) {
        int queueHeight = view.queue().isEmpty() ? 0 : 13 + Math.min(view.queue().size(), 3) * 15;
        var root = UiNodes.node("music-root", PANEL).size(WIDTH, 76 + queueHeight).tooltip("bridge.window/flat/compact/1")
                .text(word(player, "Проигрыватель", "Jukebox")).presentation(presentation.apply(player));
        long length = Math.max(1, (view.track().frames() + 49) / 50);
        var fraction = Math.clamp((double) view.seconds() / length, 0, 1);
        root.add(UiNodes.node("disc", ICON).at(8, 6).size(28, 28).text("{\"id\":\"minecraft:music_disc_13\",\"count\":1}").build(),
                label("track", view.track().title(), 43, 7, WIDTH - 51),
                label("artist", view.track().artist(), 43, 21, WIDTH - 51),
                UiNodes.node("progress", PROGRESS).at(8, 41).size(WIDTH - 80, 5).text(Double.toString(fraction)).build(),
                label("time", time(view.seconds()) + " / " + time(length), WIDTH - 67, 38, 59),
                UiNodes.node("pause", BUTTON).at(8, 53).size(53, 15).buttonState(true)
                        .text(view.paused() ? word(player, "Играть", "Resume") : word(player, "Пауза", "Pause"))
                        .action(action("pause")).build());
        if (view.manage()) {
            root.add(button("volume-down", "−", 66, 53, 14), label("volume", view.volume() + "%", 83, 55, 28),
                    button("volume-up", "+", 112, 53, 14),
                    UiNodes.node("queue-disc", BUTTON).at(151, 53).size(65, 15).text(word(player, "В очередь", "Queue disc"))
                            .tooltip(word(player, "Добавить пластинку из руки", "Queue the held disc"))
                            .action(action("queue-disc")).build());
        }
        if (!view.queue().isEmpty()) {
            root.add(label("queue-title", word(player, "В очереди", "Up next"), 8, 75, 208));
            var entries = UiNodes.node("queue", SCROLL).at(8, 88).size(WIDTH - 16, queueHeight - 13);
            for (int i = 0; i < view.queue().size(); i++) {
                var next = view.queue().get(i);
                entries.add(label("queued-" + i, next.title(), 0, 0, WIDTH - 23));
            }
            root.add(UiNodes.node("queue-area", PANEL).size(WIDTH, 76 + queueHeight).add(entries.build()).build());
        }
        return new UiDocument(PAGE, 33, root.build());
    }

    private static String time(long seconds) { return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60); }

    private static UiDocument.Node button(String id, String label, int x, int y, int width) {
        return UiNodes.node(id, BUTTON).at(x, y).size(width, 15).text(label).action(action(id)).build();
    }

    private static UiDocument.Node label(String id, String value, int x, int y, int width) {
        return UiNodes.node(id, TEXT).at(x, y).size(width, 11).text(value).build();
    }

    private static ActionId action(String id) { return new ActionId("expertchatmusic:" + id); }

    private static String word(Player player, String ru, String en) { return player.locale().getLanguage().equals("ru") ? ru : en; }

    @Override public void close() {
        owner.close();
        windows.clear();
    }
}

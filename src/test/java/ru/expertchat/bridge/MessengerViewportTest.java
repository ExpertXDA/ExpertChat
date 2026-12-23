package ru.expertchat.bridge;

import dev.expertbridge.api.AttachmentInput;
import dev.expertbridge.api.MeasuredList;
import dev.expertbridge.api.MediaView;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ru.expertchat.bridge.Dev38Messenger.*;

class MessengerViewportTest {
    @Test void buildsAValidAdaptiveDocumentWithShortHistoryAndSearch() {
        var uid = UUID.randomUUID();
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uid;
                    case "locale" -> Locale.ENGLISH;
                    case "hasPermission" -> false;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var conversation = new Conversation("local", "Local", true, false, 100, "");
        var conversations = List.of(conversation);
        var backend = new Backend() {
            @Override public List<Conversation> conversations(Player viewer) { return conversations; }
            @Override public String selectedConversation(Player viewer) { return conversation.id(); }
            @Override public CompletionStage<Page> history(Player viewer, String id, String query, Dev38Messenger.HistoryFilter filter,
                    String cursor, boolean before, int limit) { throw new UnsupportedOperationException(); }
            @Override public CompletionStage<UUID> submit(Player viewer, UUID session,
                    long request, String scope, String id, String text, UUID reply, List<UUID> attachments) {
                throw new UnsupportedOperationException();
            }
        };
        var view = new Window(conversation.id());
        view.loaded = true;
        view.searchOpen = true;
        var layout = new Dev38MessengerLayout(backend, viewer -> false);
        var empty = layout.messenger(player, view, conversations, conversation).index();
        assertEquals(20.0, empty.get("history").bounds().height());

        var rows = new ArrayList<Row>();
        for (String body : List.of("First", "Second", "Third")) {
            rows.add(new Row(UUID.randomUUID(), uid, "Player", body, Instant.now(), null, "TEXT", null, 1, "", false));
        }
        view.rows = rows;
        var document = layout.messenger(player, view, conversations, conversation);
        var nodes = document.index();
        var history = nodes.get("history");
        assertEquals(96.0, history.bounds().height());
        assertEquals("bridge.measured/bubbles/1:111", history.tooltip());
        assertEquals(3, ((MeasuredList) history.control()).rows().size());
        assertTrue(nodes.containsKey("search"));
        assertTrue(nodes.containsKey("direct"));

        view.input = new AttachmentInput(URI.create("https://example.test"), "/upload", "fixture-placeholder",
                1L, Set.of(MediaView.Format.PNG), 1_024);
        var media = layout.messenger(player, view, conversations, conversation).index();
        assertEquals(44.0, media.get("attach").bounds().height());

        view.input = null;
        var adaptive = new Dev38MessengerLayout(backend, viewer -> true)
                .messenger(player, view, conversations, conversation);
        for (String key : List.of("attach-photo", "attach-voice", "attach-gif", "attach-sticker")) {
            assertTrue(adaptive.index().containsKey(key));
            assertTrue(!adaptive.enabled(key));
        }

        var players = new ArrayList<DirectRecipient>();
        players.add(new DirectRecipient(UUID.randomUUID(), "BridgePeer"));
        for (int i = 0; i < 50; i++) players.add(new DirectRecipient(UUID.randomUUID(), "Player%02d".formatted(i)));
        var firstPage = layout.direct(player, view, players).index();
        assertTrue(firstPage.containsKey("direct-next"));
        assertTrue(firstPage.containsKey("direct-player-" + players.getFirst().id()));
        view.directPage = 1;
        var secondPage = layout.direct(player, view, players).index();
        assertTrue(secondPage.containsKey("direct-prev"));
        assertTrue(secondPage.containsKey("direct-player-" + players.getLast().id()));
        view.directName = "RIdG";
        var suggestions = layout.direct(player, view, players).index();
        assertTrue(suggestions.containsKey("direct-player-" + players.getFirst().id()));
        assertEquals(1L, suggestions.keySet().stream()
                .filter(key -> key.startsWith("direct-player-") && !key.endsWith("-label")).count());
    }
}

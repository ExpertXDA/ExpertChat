package ru.expertchat;

import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.expertchat.ChatModel.Message;
import ru.expertchat.api.ExpertChatApi.Content;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ChatStorageTest {
    @TempDir Path directory;
    private ChatStorage storage;

    @BeforeEach void open() throws Exception {
        long retention = Duration.ofDays(30).toMillis();
        storage = new ChatStorage(new ChatStorage.Setup(false, "jdbc:sqlite:" + directory.resolve("chat.db"), "", "", 32,
                retention, retention, retention, retention), Logger.getLogger("ExpertChat-test"));
        storage.open().get(5, TimeUnit.SECONDS);
    }

    @AfterEach void close() throws Exception {
        storage.closeAsync().get(5, TimeUnit.SECONDS);
    }

    @Test void privateSpaceAuthorizesWritesAndSurvivesRestart() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID moderator = UUID.randomUUID();
        UUID member = UUID.randomUUID();
        UUID outsider = UUID.randomUUID();
        String id = "space_123456789012345678901234";
        storage.createSpace(id, "Event team", owner).get();
        assertFalse(storage.inviteSpace(id, outsider, member).get());
        assertFalse(storage.acceptSpace(id, member).get());
        assertTrue(storage.inviteSpace(id, owner, moderator).get());
        assertFalse(storage.inviteSpace(id, owner, moderator).get());
        assertTrue(storage.acceptSpace(id, moderator).get());
        assertFalse(storage.acceptSpace(id, moderator).get());
        assertFalse(storage.inviteSpace(id, moderator, member).get());
        assertTrue(storage.moderateSpace(id, owner, moderator, true).get());
        assertTrue(storage.inviteSpace(id, moderator, member).get());
        assertTrue(storage.declineSpace(id, member).get());
        assertTrue(storage.inviteSpace(id, moderator, member).get());
        assertTrue(storage.acceptSpace(id, member).get());
        assertFalse(storage.removeSpaceMember(id, moderator, owner).get());
        assertTrue(storage.removeSpaceMember(id, moderator, member).get());
        assertFalse(storage.leaveSpace(id, owner).get());
        assertTrue(storage.renameSpace(id, owner, "Core team").get());
        assertTrue(storage.transferSpace(id, owner, moderator).get());
        assertFalse(storage.deleteSpace(id, owner).get());
        close();
        open();
        assertEquals(List.of(new ChatStorage.Space(id, "Core team", moderator, Set.of(owner, moderator))), storage.spaces().get());
        assertTrue(storage.deleteSpace(id, moderator).get());
        assertTrue(storage.spaces().get().isEmpty());
    }

    @Test void historyRequiresRecordedAudienceAndSupportsUnicodeSearch() throws Exception {
        UUID author = UUID.randomUUID();
        UUID nearby = UUID.randomUUID();
        UUID lateArrival = UUID.randomUUID();
        Message local = message("local", author, null, "Привет от Алисы");
        storage.save(local, Set.of(author, nearby), null).get();
        assertEquals(List.of(local.id()), storage.history(nearby, "local", null, "ПРИВЕТ", 15).get().stream().map(Message::id).toList());
        assertTrue(storage.history(lateArrival, "local", null, "", 15).get().isEmpty());
        assertNull(storage.visible(lateArrival, local.id(), false).get());
        storage.edit(local.id(), "Пока от Алисы", Component.text("Пока от Алисы")).get();
        assertTrue(storage.history(nearby, "local", null, "привет", 15).get().isEmpty());
        assertEquals(1, storage.history(nearby, "local", null, "ПОКА", 15).get().size());
    }

    @Test void privateMediaWaitsForFinalDeliveryAndSoftDeleteRevokesAccess() throws Exception {
        UUID author = UUID.randomUUID();
        UUID peer = UUID.randomUUID();
        UUID outsider = UUID.randomUUID();
        String direct = ChatModel.direct(author, peer);
        Message record = message(direct, author, peer, "caption");
        storage.save(record, Set.of(), null).get();
        assertNull(storage.visible(peer, record.id(), false).get());
        storage.recordAudience(record.id(), Set.of(author, peer)).get();
        assertEquals(record.id(), storage.visible(peer, record.id(), false).get().id());
        assertNull(storage.visible(outsider, record.id(), false).get());
        storage.delete(record.id()).get();
        assertNull(storage.visible(peer, record.id(), false).get());
        assertTrue(storage.history(peer, direct, null, "", 15).get().isEmpty());
    }

    @Test void pagingDoesNotLoseMessagesWithIdenticalTimestamps() throws Exception {
        UUID viewer = UUID.randomUUID();
        long now = System.currentTimeMillis();
        for (int i = 0; i < 4; i++) {
            Message value = new Message(UUID.randomUUID(), "global", viewer, "Alice", null, "world",
                    Content.TEXT, "page", Component.text("page"), now, null, null, 0, false, false);
            storage.save(value, Set.of(viewer), null).get();
        }
        List<Message> first = storage.history(viewer, "global", null, "", 2).get();
        Message last = first.getLast();
        List<Message> second = storage.history(viewer, "global", new ChatStorage.Cursor(last.created(), last.id()), "", 2).get();
        assertEquals(2, first.size());
        assertEquals(2, second.size());
        assertTrue(first.stream().noneMatch(second::contains));
        Message oldestOfFirst = first.getLast();
        assertEquals(first.getFirst().id(), storage.history(viewer, "global",
                new ChatStorage.Cursor(oldestOfFirst.created(), oldestOfFirst.id()), false, "", 2).get().getFirst().id());
    }

    @Test void bridgeDraftReceiptDeduplicatesOnlyWithinPlayerAndSession() throws Exception {
        UUID sender = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        var request = new ChatStorage.DraftKey(sender, session, 0);
        Message first = message("local", sender, null, "Одно сообщение");
        Message retry = message("local", sender, null, "Дубликат");
        assertTrue(storage.saveDraft(request, first, null).get().created());
        assertEquals(new ChatStorage.DraftWrite(first.id(), false), storage.saveDraft(request, retry, null).get());
        assertEquals(first.id(), storage.draftReceipt(request).get());
        assertNull(storage.visible(other, first.id(), false).get());
        assertNull(storage.visible(sender, retry.id(), false).get());
        assertTrue(storage.saveDraft(new ChatStorage.DraftKey(sender, UUID.randomUUID(), 0), retry, null).get().created());
        Message anotherOwner = message("local", other, null, "Другой игрок");
        assertTrue(storage.saveDraft(new ChatStorage.DraftKey(other, session, 0), anotherOwner, null).get().created());
    }

    @Test void directPeersOnlyIncludeViewerConversations() throws Exception {
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        UUID charlie = UUID.randomUUID();
        storage.user(alice, "Alice").get();
        storage.user(bob, "Bob").get();
        storage.user(charlie, "Charlie").get();
        storage.save(message(ChatModel.direct(alice, bob), alice, bob, "First"), Set.of(alice, bob), null).get();
        assertEquals(List.of(new ChatStorage.DirectPeer(bob, "Bob")), storage.directPeers(alice).get());
        assertEquals(List.of(new ChatStorage.DirectPeer(alice, "Alice")), storage.directPeers(bob).get());
        assertEquals(List.of(), storage.directPeers(charlie).get());
    }

    private static Message message(String channel, UUID author, UUID peer, String text) {
        return new Message(UUID.randomUUID(), channel, author, "Alice", peer, "world", peer == null ? Content.TEXT : Content.IMAGE,
                text, Component.text(text), System.currentTimeMillis(), null, peer == null ? null : UUID.randomUUID(), 0, false, false);
    }
}

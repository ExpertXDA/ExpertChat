package ru.expertchat;

import net.kyori.adventure.text.Component;
import ru.expertchat.api.ExpertChatApi.Content;
import ru.expertchat.api.ExpertChatApi.Restriction;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class ChatModel {
    enum Mode { PREFIX, TOGGLE, SELECTOR }
    record Preferences(Map<String, String> values, Set<UUID> ignored) {
        static final Preferences DEFAULT = new Preferences(Map.of(), Set.of());

        Preferences {
            values = Map.copyOf(values);
            ignored = Set.copyOf(ignored);
        }

        String get(String key, String fallback) { return values.getOrDefault(key, fallback); }
        boolean on(String key, boolean fallback) { return Boolean.parseBoolean(get(key, Boolean.toString(fallback))); }
        Mode mode() { return Mode.valueOf(get("mode", "PREFIX")); }
        Preferences set(String key, String value) {
            Map<String, String> updated = new HashMap<>(values);
            updated.put(key, value);
            return new Preferences(updated, ignored);
        }
        Preferences toggleIgnore(UUID other) {
            Set<UUID> updated = new HashSet<>(ignored);
            if (!updated.remove(other)) {
                updated.add(other);
            }
            return new Preferences(values, updated);
        }
    }

    record Media(UUID id, Content kind) {}

    record Message(UUID id, String destination, UUID author, String authorName, UUID peer, String world,
                   Content kind, String text, Component body, long created, UUID reply, UUID attachment,
                   long edited, boolean deleted, boolean pinned, java.util.List<Media> extraMedia) {
        Message {
            extraMedia = java.util.List.copyOf(extraMedia);
        }

        Message(UUID id, String destination, UUID author, String authorName, UUID peer, String world, Content kind,
                String text, Component body, long created, UUID reply, UUID attachment, long edited, boolean deleted, boolean pinned) {
            this(id, destination, author, authorName, peer, world, kind, text, body, created, reply, attachment,
                    edited, deleted, pinned, java.util.List.of());
        }

        java.util.List<Media> media() {
            if (attachment == null || kind == Content.CARD) return java.util.List.of();
            if (extraMedia.isEmpty()) return java.util.List.of(new Media(attachment, kind));
            var result = new java.util.ArrayList<Media>(extraMedia.size() + 1);
            result.add(new Media(attachment, kind));
            result.addAll(extraMedia);
            return java.util.List.copyOf(result);
        }

        boolean direct() { return peer != null; }
    }

    record Card(UUID id, UUID message, String type, byte[] items, long expires) {}
    record Penalty(UUID id, UUID player, Restriction kind, String actor, String reason, long created, long expires,
                   String revokedBy, long revokedAt) {
        boolean active(long now) { return revokedAt == 0 && (expires == 0 || expires > now); }
    }
    record Report(UUID id, UUID message, UUID author, String reason, long created, String handledBy) {}

    static String direct(UUID first, UUID second) {
        return first.compareTo(second) < 0 ? "dm:" + first + ":" + second : "dm:" + second + ":" + first;
    }
}

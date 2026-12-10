package ru.expertchat.voice;

import dev.expertbridge.api.Multimedia.VideoInput;
import org.bukkit.entity.Player;

import java.util.Set;
import java.util.UUID;

public interface CallPolicy {
    boolean muted(Player player, boolean includeFullMute);

    default boolean proximityMuted(Player player) { return false; }
    default boolean visible(Player viewer, Player subject) { return viewer.canSee(subject); }
    default boolean groupMember(String group, Player player) { return false; }
    default Set<UUID> ignoredPublishers(UUID player) { return Set.of(); }
    default Set<VideoInput> allowedVideoInputs(UUID player) { return Set.of(VideoInput.values()); }

    boolean accepts(Player target, Player inviter, boolean group);

    void record(CallHistoryEntry entry);

    default boolean openPanel(Player viewer) { return false; }

    default boolean toast(Player target, UUID invitation, String title, String body,
                          String acceptLabel, String declineLabel, int ttlMillis) {
        return false;
    }

    default void dismiss(Player target, UUID invitation) {}
}

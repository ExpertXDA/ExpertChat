package ru.expertchat.voice;

import java.util.UUID;
import java.util.Set;
import org.bukkit.entity.Player;

interface VoiceProvider extends AutoCloseable {
    boolean available();

    VoiceState state(UUID player);
    default boolean transportReady(UUID player) { return state(player).connected(); }
    default Set<UUID> activeSpeakers(UUID player, UUID group) { return Set.of(); }
    default dev.expertbridge.api.Multimedia.Access effectiveAudio(UUID player, UUID group) {
        return transportReady(player) ? new dev.expertbridge.api.Multimedia.Access(
                microphoneEnabled(player, group), listeningEnabled(player, group)) : null;
    }

    UUID openGroup();

    boolean join(UUID player, UUID group);

    default boolean move(UUID player, UUID from, UUID to) { return false; }

    default boolean microphone(UUID player, UUID group, boolean enabled) { return false; }
    default boolean microphoneEnabled(UUID player, UUID group) { return false; }
    default boolean listening(UUID player, UUID group, boolean enabled) { return false; }
    default boolean listeningEnabled(UUID player, UUID group) { return true; }
    default void voiceMenu(UUID group, dev.expertbridge.api.Multimedia.VoiceMenu menu) { }

    default void revoke(UUID player, UUID group) {
    }

    boolean restore(UUID player, UUID callGroup, UUID previousGroup, boolean canRestorePrevious, boolean reconnecting);

    boolean closeGroup(UUID group);
    default boolean canJoin(Player player) { return player.hasPermission("voicechat.groups"); }
    default void speechDelegates(java.util.Set<String> plugins) {}
    default void video(boolean enabled) { }
    default UUID videoChannel(UUID player) { return null; }
    default UUID nativeAudioChannel(UUID player) { return null; }
    default void proximity(double radius) { }
    default void returnToProximity(Player player, boolean canSpeak) { }
    default void tick(java.util.function.Predicate<Player> canSpeak) { }
    @Override default void close() { }

    record VoiceState(boolean connected, UUID group) {
        static final VoiceState OFFLINE = new VoiceState(false, null);
    }
}

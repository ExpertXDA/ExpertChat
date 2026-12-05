package ru.expertchat.voice;

import java.util.UUID;
import org.bukkit.entity.Player;

interface VoiceProvider extends AutoCloseable {
    boolean available();

    VoiceState state(UUID player);

    UUID openGroup();

    boolean join(UUID player, UUID group);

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

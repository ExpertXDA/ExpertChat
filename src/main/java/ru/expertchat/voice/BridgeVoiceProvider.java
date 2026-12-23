package ru.expertchat.voice;

import dev.expertbridge.api.ExpertBridgeApi;
import dev.expertbridge.api.Multimedia;
import dev.expertbridge.api.Multimedia.Access;
import dev.expertbridge.api.Multimedia.Category;
import dev.expertbridge.api.Multimedia.Channel;
import dev.expertbridge.api.Multimedia.Format;
import dev.expertbridge.api.Multimedia.Policy;
import dev.expertbridge.api.Multimedia.Provider;
import dev.expertbridge.api.Multimedia.Routing;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/** Reuses the existing call policy and lifecycle with private Bridge media channels. */
final class BridgeVoiceProvider implements VoiceProvider {
    private record Room(Channel audio, Channel video, boolean speakerTracking) implements AutoCloseable {
        @Override public void close() {
            try { audio.close(); }
            finally { if (video != null) video.close(); }
        }
    }

    private static final Policy VOICE = new Policy(Format.PCM_16K_MONO, Routing.DIRECT, Category.SPEECH, 0, 1);
    private static final Policy VIDEO = new Policy(Format.JPEG, Routing.DIRECT, Category.PRESENTATION, 0, 1);
    private final JavaPlugin plugin;
    private final ExpertBridgeApi bridge;
    private final Multimedia service;
    private final CallPolicy callPolicy;
    private final Map<UUID, Room> rooms = new HashMap<>();
    private final Map<UUID, UUID> memberships = new HashMap<>();
    private final Set<UUID> transmitting = new HashSet<>();
    private final Set<UUID> deafened = new HashSet<>();
    private Multimedia.Owner owner;
    private boolean video;
    private Set<String> speechDelegates = Set.of();
    private double proximityRadius;
    private Channel proximity;
    private final Set<UUID> nearby = new HashSet<>();

    static VoiceProvider find(JavaPlugin plugin, CallPolicy callPolicy) {
        if (!plugin.getServer().getPluginManager().isPluginEnabled("ExpertBridge")) return null;
        var bridge = plugin.getServer().getServicesManager().load(ExpertBridgeApi.class);
        if (bridge == null || !bridge.hasMultimedia()) return null;
        return new BridgeVoiceProvider(plugin, bridge, callPolicy);
    }

    private BridgeVoiceProvider(JavaPlugin plugin, ExpertBridgeApi bridge, CallPolicy callPolicy) {
        this.plugin = plugin;
        this.callPolicy = callPolicy;
        this.bridge = bridge;
        service = bridge.multimedia();
    }

    @Override public boolean available() {
        return plugin.isEnabled() && plugin.getServer().getServicesManager().load(ExpertBridgeApi.class) == bridge
                && bridge.hasMultimedia();
    }

    @Override public boolean canJoin(Player player) { return true; }
    @Override public void speechDelegates(Set<String> plugins) {
        speechDelegates = Set.copyOf(plugins);
        rooms.values().forEach(room -> applySpeechDelegates(room.audio()));
        if (proximity != null) applySpeechDelegates(proximity);
    }

    private void applySpeechDelegates(Channel channel) {
        try {
            channel.speechProcessors(speechDelegates);
        } catch (NoSuchMethodError | UnsupportedOperationException olderBridge) {
            try {
                channel.speechDelegates(speechDelegates);
            } catch (LinkageError | UnsupportedOperationException unavailable) {
                // Older SDKs still route calls without speech processors.
            }
        }
    }

    @Override public void video(boolean enabled) {
        if (video && !enabled) rooms.replaceAll((id, room) -> {
            if (room.video() != null) room.video().close();
            return new Room(room.audio(), null, room.speakerTracking());
        });
        video = enabled;
    }

    @Override public UUID nativeAudioChannel(UUID player) {
        var room = rooms.get(memberships.get(player));
        return room != null && available() && service.capabilities(player).activeAudio() == Provider.NATIVE
                ? room.audio().id() : null;
    }

    @Override public UUID videoChannel(UUID player) {
        var room = rooms.get(memberships.get(player));
        return room == null || room.video() == null || !available() || !service.capabilities(player).video()
                ? null : room.video().id();
    }

    @Override public void proximity(double radius) {
        if (radius == proximityRadius) return;
        if (proximity != null) proximity.close();
        proximity = null;
        nearby.clear();
        proximityRadius = radius;
    }

    @Override public void tick(java.util.function.Predicate<Player> canSpeak) {
        if (!available()) return;
        memberships.forEach((player, roomId) -> {
            audioAccess(rooms.get(roomId), player, transmitting.contains(player), !deafened.contains(player));
            if (video) updateVideoAccess(player, roomId);
        });
        if (proximityRadius <= 0) return;
        var candidates = plugin.getServer().getOnlinePlayers().stream()
                .filter(player -> !memberships.containsKey(player.getUniqueId()))
                .filter(player -> !service.capabilities(player.getUniqueId()).availableAudio().isEmpty())
                .limit(128).toList();
        if (candidates.isEmpty()) {
            if (proximity != null) proximity.close();
            proximity = null;
            nearby.clear();
            releaseIdleOwner();
            return;
        }
        var active = new java.util.HashSet<UUID>();
        for (var player : candidates) active.add(player.getUniqueId());
        for (var id : Set.copyOf(nearby)) if (!active.contains(id)) removeFromProximity(id);
        for (var player : candidates) grantProximity(player.getUniqueId(), canSpeak.test(player));
    }

    @Override public void returnToProximity(Player player, boolean canSpeak) {
        var id = player.getUniqueId();
        if (proximityRadius <= 0 || !available() || memberships.containsKey(id)
                || nearby.size() >= 128 || service.capabilities(id).availableAudio().isEmpty()) return;
        // Restore demand in the same server turn so the voice client keeps its transport.
        grantProximity(id, canSpeak);
    }

    private void grantProximity(UUID id, boolean canSpeak) {
        if (owner == null) owner = service.owner(plugin.getName());
        if (proximity == null) {
            proximity = owner.open(new Policy(Format.PCM_16K_MONO, Routing.SPATIAL, Category.SPEECH, proximityRadius, 1));
            applySpeechDelegates(proximity);
        }
        proximity.access(id, new Access(canSpeak, true), callPolicy.ignoredPublishers(id));
        nearby.add(id);
    }

    private void removeFromProximity(UUID id) {
        if (nearby.remove(id) && proximity != null) proximity.access(id, Access.NONE);
    }

    @Override public VoiceState state(UUID player) {
        if (!available() || service.capabilities(player).availableAudio().isEmpty()) return VoiceState.OFFLINE;
        return new VoiceState(true, memberships.get(player));
    }

    @Override public boolean transportReady(UUID player) {
        return available() && service.capabilities(player).activeAudio() != null;
    }

    @Override public Set<UUID> activeSpeakers(UUID player, UUID group) {
        var room = rooms.get(group);
        return room == null || !room.speakerTracking() ? Set.of() : room.audio().activeSpeakers(player);
    }

    @Override public Access effectiveAudio(UUID player, UUID group) {
        var room = rooms.get(group);
        if (room == null) return null;
        try { return room.audio().effectiveAudioAccess(player); }
        catch (NoSuchMethodError olderBridge) { return VoiceProvider.super.effectiveAudio(player, group); }
    }

    @Override public UUID openGroup() {
        if (!available()) return null;
        if (owner == null) owner = service.owner(plugin.getName());
        var audio = owner.open(VOICE);
        try {
            boolean speakerTracking = true;
            try { audio.trackSpeaking(true); }
            catch (NoSuchMethodError | UnsupportedOperationException olderBridge) { speakerTracking = false; }
            applySpeechDelegates(audio);
            var room = new Room(audio, video ? owner.open(VIDEO) : null, speakerTracking);
            rooms.put(audio.id(), room);
            return audio.id();
        } catch (RuntimeException failure) {
            audio.close();
            throw failure;
        }
    }

    @Override public boolean join(UUID player, UUID roomId) {
        var room = rooms.get(roomId);
        if (room == null || !state(player).connected() || memberships.containsKey(player)) return false;
        removeFromProximity(player);
        audioAccess(room, player, false, true);
        try {
            updateVideoAccess(player, roomId);
            memberships.put(player, roomId);
            return true;
        } catch (RuntimeException failure) {
            room.audio().access(player, Access.NONE);
            throw failure;
        }
    }

    @Override public boolean microphone(UUID player, UUID roomId, boolean enabled) {
        var room = rooms.get(roomId);
        if (room == null || !roomId.equals(memberships.get(player))) return false;
        audioAccess(room, player, enabled, !deafened.contains(player));
        if (enabled) transmitting.add(player);
        else transmitting.remove(player);
        return true;
    }

    @Override public boolean listening(UUID player, UUID roomId, boolean enabled) {
        var room = rooms.get(roomId);
        if (room == null || !roomId.equals(memberships.get(player))) return false;
        audioAccess(room, player, transmitting.contains(player), enabled);
        if (enabled) deafened.remove(player);
        else deafened.add(player);
        return true;
    }

    @Override public boolean listeningEnabled(UUID player, UUID roomId) {
        return roomId.equals(memberships.get(player)) && !deafened.contains(player);
    }

    private void audioAccess(Room room, UUID player, boolean publish, boolean subscribe) {
        room.audio().access(player, new Access(publish, subscribe), callPolicy.ignoredPublishers(player));
    }

    @Override public boolean move(UUID player, UUID from, UUID to) {
        Room oldRoom = rooms.get(from), nextRoom = rooms.get(to);
        if (oldRoom == null || nextRoom == null || !from.equals(memberships.get(player)) || !available()) return false;
        boolean speaking = transmitting.contains(player);
        var excluded = callPolicy.ignoredPublishers(player);
        oldRoom.audio().access(player, Access.NONE);
        try {
            if (oldRoom.video() != null) oldRoom.video().access(player, Access.NONE);
            nextRoom.audio().access(player, new Access(false, true), excluded);
            updateVideoAccess(player, to);
        } catch (RuntimeException failure) {
            nextRoom.audio().access(player, Access.NONE);
            if (nextRoom.video() != null) nextRoom.video().access(player, Access.NONE);
            oldRoom.audio().access(player, new Access(speaking, !deafened.contains(player)), excluded);
            updateVideoAccess(player, from);
            throw failure;
        }
        memberships.put(player, to);
        transmitting.remove(player);
        deafened.remove(player);
        return true;
    }

    @Override public boolean microphoneEnabled(UUID player, UUID roomId) {
        return roomId.equals(memberships.get(player)) && transmitting.contains(player);
    }

    @Override public void voiceMenu(UUID group, Multimedia.VoiceMenu menu) {
        Room room = rooms.get(group);
        if (room == null) return;
        try { room.audio().voiceMenu(menu); }
        catch (LinkageError | UnsupportedOperationException olderBridge) {
            // Older Bridge keeps the normal command and ExpertChat UI entry points.
        }
    }

    private void updateVideoAccess(UUID player, UUID roomId) {
        var room = rooms.get(roomId);
        if (room != null && room.video() != null)
            room.video().videoAccess(player, service.capabilities(player).video() ? Access.BOTH : Access.NONE,
                    callPolicy.allowedVideoInputs(player), callPolicy.ignoredPublishers(player));
    }

    @Override public void revoke(UUID player, UUID roomId) {
        if (!memberships.remove(player, roomId)) return;
        transmitting.remove(player);
        deafened.remove(player);
        var room = rooms.get(roomId);
        if (room == null || !available()) return;
        try { room.audio().access(player, Access.NONE); }
        finally { if (room.video() != null) room.video().access(player, Access.NONE); }
    }

    @Override public boolean restore(UUID player, UUID callGroup, UUID previousGroup, boolean canRestorePrevious, boolean reconnecting) {
        revoke(player, callGroup);
        return true;
    }

    @Override public boolean closeGroup(UUID group) {
        var room = rooms.remove(group);
        var members = memberships.entrySet().iterator();
        while (members.hasNext()) {
            var member = members.next();
            if (!group.equals(member.getValue())) continue;
            transmitting.remove(member.getKey());
            deafened.remove(member.getKey());
            members.remove();
        }
        if (room != null) room.close();
        releaseIdleOwner();
        return true;
    }

    private void releaseIdleOwner() {
        if (rooms.isEmpty() && proximity == null && owner != null) {
            owner.close();
            owner = null;
        }
    }

    @Override public void close() {
        proximity(0);
        new ArrayList<>(rooms.keySet()).forEach(this::closeGroup);
        releaseIdleOwner();
    }
}

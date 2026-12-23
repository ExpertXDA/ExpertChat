package ru.expertchat.voice;

import de.maxhenkel.voicechat.api.BukkitVoicechatService;
import de.maxhenkel.voicechat.api.Group;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.JoinGroupEvent;
import de.maxhenkel.voicechat.api.events.SoundPacketEvent;
import de.maxhenkel.voicechat.api.events.StaticSoundPacketEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStoppedEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Objects;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

final class SimpleVoiceProvider implements VoiceProvider, VoicechatPlugin {
    private final Map<UUID, Set<UUID>> groups = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> transmitting = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> deafened = new ConcurrentHashMap<>();
    private record Speech(UUID group, long heard) {}
    private final Map<UUID, Speech> speech = new ConcurrentHashMap<>();
    private final ThreadLocal<Admission> approvedJoin = new ThreadLocal<>();
    private volatile VoicechatServerApi api;

    static VoiceProvider register(JavaPlugin plugin) {
        BukkitVoicechatService service = plugin.getServer().getServicesManager().load(BukkitVoicechatService.class);
        if (service == null) {
            plugin.getLogger().warning("Simple Voice Chat is installed but its Bukkit service is absent.");
            return DisabledVoiceProvider.INSTANCE;
        }
        SimpleVoiceProvider provider = new SimpleVoiceProvider();
        service.registerPlugin(provider);
        return provider;
    }

    @Override
    public String getPluginId() {
        return "expertchat";
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(VoicechatServerStartedEvent.class, event -> api = event.getVoicechat());
        registration.registerEvent(VoicechatServerStoppedEvent.class, event -> {
            api = null;
            groups.clear();
            transmitting.clear();
            deafened.clear();
            speech.clear();
        });
        registration.registerEvent(JoinGroupEvent.class, this::checkAdmission, Integer.MAX_VALUE);
        registration.registerEvent(StaticSoundPacketEvent.class, this::checkAudioMembership, Integer.MAX_VALUE);
    }

    private void checkAdmission(JoinGroupEvent event) {
        UUID group = event.getGroup().getId();
        if (!groups.containsKey(group)) {
            return;
        }
        VoicechatConnection connection = event.getConnection();
        Admission admission = approvedJoin.get();
        if (admission == null || connection == null || !admission.group.equals(group)
                || !admission.player.equals(connection.getPlayer().getUuid())) {
            event.cancel();
        }
    }

    private void checkAudioMembership(StaticSoundPacketEvent event) {
        VoicechatConnection sender = event.getSenderConnection();
        VoicechatConnection receiver = event.getReceiverConnection();
        UUID senderGroup = groupId(sender);
        UUID receiverGroup = groupId(receiver);
        Set<UUID> senderMembers = senderGroup == null ? null : groups.get(senderGroup);
        Set<UUID> receiverMembers = receiverGroup == null ? null : groups.get(receiverGroup);
        if (senderMembers == null && receiverMembers == null) {
            return;
        }
        // A plugin can veto SVC group changes. Revoked call members still lose audio immediately.
        if (!SoundPacketEvent.SOURCE_GROUP.equals(event.getSource()) || senderMembers == null
                || !senderGroup.equals(receiverGroup) || !senderMembers.contains(sender.getPlayer().getUuid())
                || !senderGroup.equals(transmitting.get(sender.getPlayer().getUuid()))
                || !senderMembers.contains(receiver.getPlayer().getUuid())
                || senderGroup.equals(deafened.get(receiver.getPlayer().getUuid()))) {
            event.cancel();
            return;
        }
        UUID speaker = sender.getPlayer().getUuid();
        long time = System.nanoTime();
        Speech previous = speech.get(speaker);
        if (previous == null || !senderGroup.equals(previous.group()) || time - previous.heard() >= 80_000_000L)
            speech.put(speaker, new Speech(senderGroup, time));
    }

    @Override
    public boolean available() {
        VoicechatServerApi current = api;
        return current != null && current.getServerConfig().getBoolean("enable_groups", true);
    }

    @Override
    public VoiceState state(UUID player) {
        VoicechatServerApi current = api;
        VoicechatConnection connection = current == null ? null : current.getConnectionOf(player);
        if (connection == null) {
            return VoiceState.OFFLINE;
        }
        return new VoiceState(connection.isInstalled() && connection.isConnected(), groupId(connection));
    }

    @Override
    public UUID openGroup() {
        VoicechatServerApi current = api;
        if (current == null || !available()) {
            return null;
        }
        UUID id = UUID.randomUUID();
        groups.put(id, ConcurrentHashMap.newKeySet());
        boolean created = false;
        try {
            current.groupBuilder()
                    .setId(id)
                    .setName("ExpertChat call")
                    .setHidden(true)
                    .setPassword(UUID.randomUUID().toString())
                    .setType(Group.Type.ISOLATED)
                    .setPersistent(true)
                    .build();
            created = current.getGroup(id) != null;
            return created ? id : null;
        } finally {
            if (!created) {
                closeGroup(id);
            }
        }
    }

    @Override
    public boolean join(UUID player, UUID group) {
        VoicechatServerApi current = api;
        Set<UUID> members = groups.get(group);
        if (current == null || members == null) {
            return false;
        }
        VoicechatConnection connection = current.getConnectionOf(player);
        Group destination = current.getGroup(group);
        if (connection == null || !connection.isInstalled() || !connection.isConnected() || destination == null) {
            return false;
        }
        approvedJoin.set(new Admission(player, group));
        try {
            connection.setGroup(destination);
            boolean joined = group.equals(groupId(current.getConnectionOf(player)));
            if (joined) {
                members.add(player);
            }
            return joined;
        } finally {
            approvedJoin.remove();
        }
    }

    @Override public boolean microphone(UUID player, UUID group, boolean enabled) {
        Set<UUID> members = groups.get(group);
        if (members == null || !members.contains(player)) return false;
        if (enabled) transmitting.put(player, group);
        else {
            transmitting.remove(player, group);
            speech.remove(player);
        }
        return true;
    }

    @Override public boolean move(UUID player, UUID from, UUID to) {
        if (!from.equals(state(player).group()) || !join(player, to)) return false;
        revoke(player, from);
        return true;
    }

    @Override public boolean microphoneEnabled(UUID player, UUID group) {
        return group.equals(transmitting.get(player));
    }

    @Override public boolean listening(UUID player, UUID group, boolean enabled) {
        Set<UUID> members = groups.get(group);
        if (members == null || !members.contains(player)) return false;
        if (enabled) deafened.remove(player, group);
        else deafened.put(player, group);
        return true;
    }

    @Override public boolean listeningEnabled(UUID player, UUID group) {
        return !group.equals(deafened.get(player));
    }

    @Override public Set<UUID> activeSpeakers(UUID player, UUID group) {
        Set<UUID> members = groups.get(group);
        if (members == null || !members.contains(player)) return Set.of();
        boolean listening = listeningEnabled(player, group);
        long time = System.nanoTime();
        var result = new java.util.HashSet<UUID>();
        for (var member : members) {
            if ((!listening && !member.equals(player)) || !group.equals(transmitting.get(member))) continue;
            Speech last = speech.get(member);
            if (last != null && group.equals(last.group()) && time - last.heard() < 650_000_000L) result.add(member);
        }
        return Set.copyOf(result);
    }

    @Override public void revoke(UUID player, UUID group) {
        transmitting.remove(player, group);
        deafened.remove(player, group);
        speech.computeIfPresent(player, (id, activity) -> group.equals(activity.group()) ? null : activity);
        Set<UUID> members = groups.get(group);
        if (members != null) {
            members.remove(player);
        }
    }

    @Override
    public boolean restore(UUID player, UUID callGroup, UUID previousGroup, boolean canRestorePrevious, boolean reconnecting) {
        revoke(player, callGroup);
        VoicechatServerApi current = api;
        VoicechatConnection connection = current == null ? null : current.getConnectionOf(player);
        if (connection == null) {
            return false;
        }
        UUID currentGroup = groupId(connection);
        boolean stillInCall = callGroup.equals(currentGroup);
        if (!stillInCall && !(reconnecting && currentGroup == null && connection.isConnected())) {
            return true;
        }
        Group previous = !canRestorePrevious || previousGroup == null || groups.containsKey(previousGroup)
                ? null : current.getGroup(previousGroup);
        if (previous != null) {
            connection.setGroup(previous);
        }
        if (callGroup.equals(groupId(current.getConnectionOf(player)))) {
            connection.setGroup(null);
        }
        return !Objects.equals(callGroup, groupId(current.getConnectionOf(player)));
    }

    @Override
    public boolean closeGroup(UUID group) {
        VoicechatServerApi current = api;
        Set<UUID> members = groups.get(group);
        if (members == null) {
            return true;
        }
        members.clear();
        transmitting.values().removeIf(group::equals);
        deafened.values().removeIf(group::equals);
        speech.values().removeIf(activity -> group.equals(activity.group()));
        if (current == null || current.getGroup(group) == null || current.removeGroup(group)) {
            groups.remove(group);
            return true;
        }
        return false;
    }

    private static UUID groupId(VoicechatConnection connection) {
        Group group = connection == null ? null : connection.getGroup();
        return group == null ? null : group.getId();
    }

    private record Admission(UUID player, UUID group) {
    }
}

package ru.expertchat.voice;

import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import ru.expertchat.voice.CallHistoryEntry.Kind;
import ru.expertchat.voice.CallHistoryEntry.Outcome;
import ru.expertchat.voice.VoiceProvider.VoiceState;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

import static ru.expertchat.voice.CallMessages.*;

/** Server-thread entry point for command and integration-driven call actions. */
public final class CallService implements Listener, AutoCloseable {
    private static final String USER_PERMISSION = "expertchat.call";
    private static final Duration VOICE_TIMEOUT = Duration.ofSeconds(10);

    private final JavaPlugin plugin;
    private final CallPolicy policy;
    private final VoiceProvider voice;
    private final BukkitTask ticker;
    private final Map<UUID, ActiveCall> calls = new HashMap<>();
    private final Map<UUID, ActiveCall> byMember = new HashMap<>();
    private final Map<UUID, Invitation> byInvitee = new HashMap<>();
    private final Map<UUID, Instant> lastInvite = new HashMap<>();
    private final Map<UUID, Recovery> recoveries = new HashMap<>();
    private final Map<UUID, Instant> lostVoice = new HashMap<>();
    private final Map<UUID, SwitchRequest> switches = new HashMap<>();
    private final Set<UUID> retiredGroups = new HashSet<>();
    private final CallAllocationLimiter allocations = new CallAllocationLimiter(CallSettings.DEFAULT);
    private CallSettings settings = CallSettings.DEFAULT;
    private boolean closed;

    private CallService(JavaPlugin plugin, CallPolicy policy, VoiceProvider voice) {
        this.plugin = plugin;
        this.policy = policy;
        this.voice = voice;
        reload();
        PluginCommand command = Objects.requireNonNull(plugin.getCommand("call"), "Declare the call command in plugin.yml");
        CallCommand handler = new CallCommand(this);
        command.setExecutor(handler);
        command.setTabCompleter(handler);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        ticker = plugin.getServer().getScheduler().runTaskTimer(plugin, this::recheck, 10L, 10L);
    }

    public static CallService install(JavaPlugin plugin, CallPolicy policy) {
        var options = YamlConfiguration.loadConfiguration(new java.io.File(plugin.getDataFolder(), "calls.yml"));
        String selection = options.getString("provider", "auto");
        VoiceProvider provider = null;
        if (!"simple-voice-chat".equalsIgnoreCase(selection) && !"disabled".equalsIgnoreCase(selection)) {
            try {
                provider = BridgeVoiceProvider.find(plugin, policy);
            } catch (LinkageError | RuntimeException error) {
                plugin.getLogger().log(Level.FINE, "ExpertBridge Multimedia API unavailable", error);
            }
        }
        if (provider == null && !"bridge".equalsIgnoreCase(selection) && !"disabled".equalsIgnoreCase(selection)
                && plugin.getServer().getPluginManager().isPluginEnabled("voicechat")) {
            try {
                provider = SimpleVoiceProvider.register(plugin);
            } catch (LinkageError | RuntimeException error) {
                plugin.getLogger().log(Level.WARNING, "Simple Voice Chat integration could not load", error);
            }
        }
        return new CallService(plugin, Objects.requireNonNull(policy, "policy"),
                provider == null ? DisabledVoiceProvider.INSTANCE : provider);
    }

    public boolean reload() {
        Path file = plugin.getDataFolder().toPath().resolve("calls.yml");
        try {
            if (Files.notExists(file)) {
                plugin.saveResource("calls.yml", false);
            }
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.load(file.toFile());
            double radius = yaml.getDouble("bridge-proximity-radius", 48);
            if (!Double.isFinite(radius) || radius < 1 || radius > 256)
                throw new IllegalArgumentException("bridge-proximity-radius must be between 1 and 256");
            settings = CallSettings.read(yaml);
            allocations.configure(settings);
            List<String> delegates = yaml.contains("bridge-speech-delegates")
                    ? yaml.getStringList("bridge-speech-delegates") : List.of("ExpertMagic");
            if (delegates.size() > 8 || delegates.stream().anyMatch(name -> !name.matches("[a-zA-Z0-9_.-]{1,64}")))
                throw new IllegalArgumentException("Invalid bridge-speech-delegates");
            voice.speechDelegates(Set.copyOf(delegates));
            voice.video(yaml.getBoolean("bridge-video", true));
            voice.proximity(yaml.getBoolean("bridge-proximity", false) ? radius : 0);
            recheck();
            return true;
        } catch (IOException | InvalidConfigurationException | IllegalArgumentException error) {
            plugin.getLogger().warning("Keeping current calls.yml settings: " + error.getMessage());
            return false;
        }
    }

    public boolean available() {
        return !closed && settings.enabled() && voice.available();
    }

    public record Participant(UUID id, String name, boolean organizer) {}
    public enum LinkState { IDLE, CONNECTING, CONNECTED, RECONNECTING, LOST, UNAVAILABLE }

    public Set<UUID> connectedViewers() { return Set.copyOf(byMember.keySet()); }

    public long connectedSeconds(Player viewer) {
        ActiveCall call = byMember.get(viewer.getUniqueId());
        return call == null ? 0 : Math.max(0, java.time.Duration.between(call.started, Instant.now()).toSeconds());
    }

    public record RoomView(UUID id, boolean group, boolean organizer, boolean invited, String inviter,
                           List<Participant> participants, boolean microphoneEnabled, UUID ringingPeer, boolean outgoing) {
        public RoomView { participants = List.copyOf(participants); }
    }

    public RoomView room(Player viewer) {
        UUID id = viewer.getUniqueId();
        ActiveCall call = byMember.get(id);
        if (call == null) {
            Invitation pending = byInvitee.get(id);
            if (pending != null) return new RoomView(null, pending.group(), false, true,
                    visibleName(viewer, pending.inviter), List.of(), false, pending.inviter, false);
            Invitation outgoing = outgoingPersonal(id);
            return new RoomView(null, false, false, false, outgoing == null ? "" : visibleName(viewer, outgoing.invitee),
                    List.of(), false, outgoing == null ? null : outgoing.invitee, outgoing != null);
        }
        var roster = call.members.keySet().stream().map(this::online)
                .filter(subject -> visibleParticipant(viewer, subject))
                .map(subject -> new Participant(subject.getUniqueId(), subject.getName(), subject.getUniqueId().equals(call.organizer)))
                .toList();
        return new RoomView(call.id, call.kind == Kind.GROUP, id.equals(call.organizer), false, "", roster,
                voice.microphoneEnabled(id, call.group), null, false);
    }

    public void microphone(Player player, String mode) {
        ActiveCall call = callOf(player);
        if (call == null || !eligible(player, true)) return;
        boolean enabled = switch (mode == null ? "toggle" : mode) {
            case "on" -> true;
            case "off" -> false;
            case "toggle" -> !voice.microphoneEnabled(player.getUniqueId(), call.group);
            default -> { CallMessages.HELP.send(player); yield voice.microphoneEnabled(player.getUniqueId(), call.group); }
        };
        if (!voice.microphone(player.getUniqueId(), call.group, enabled)) {
            CONNECT_FAILED.send(player);
        } else if (player.locale().getLanguage().equals("ru")) {
            player.sendMessage(enabled ? "Передача голоса в звонок включена." : "Передача голоса в звонок выключена.");
        } else {
            player.sendMessage(enabled ? "Call microphone enabled." : "Call microphone disabled.");
        }
    }

    public UUID nativeAudioChannel(Player player) {
        return voice.nativeAudioChannel(player.getUniqueId());
    }

    public boolean listeningEnabled(Player player) {
        ActiveCall call = byMember.get(player.getUniqueId());
        return call != null && voice.listeningEnabled(player.getUniqueId(), call.group);
    }

    public boolean listening(Player player, boolean enabled) {
        ActiveCall call = byMember.get(player.getUniqueId());
        return call != null && available() && player.hasPermission("expertchat.call")
                && voice.listening(player.getUniqueId(), call.group, enabled);
    }

    public LinkState linkState(Player viewer) {
        if (!available()) return LinkState.UNAVAILABLE;
        UUID id = viewer.getUniqueId();
        ActiveCall call = byMember.get(id);
        if (call == null) return lostVoice.containsKey(id) ? LinkState.LOST : LinkState.IDLE;
        var link = call.links.get(id);
        return link == null ? (voice.transportReady(id) ? LinkState.CONNECTED : LinkState.CONNECTING) : link.state();
    }

    public Set<UUID> activeSpeakers(Player viewer) {
        ActiveCall call = byMember.get(viewer.getUniqueId());
        if (call == null) return Set.of();
        Set<UUID> active = voice.activeSpeakers(viewer.getUniqueId(), call.group);
        if (active.isEmpty()) return active;
        Set<UUID> ignored = policy.ignoredPublishers(viewer.getUniqueId());
        var visible = new HashSet<UUID>();
        for (var member : active) {
            if (call.members.containsKey(member) && !ignored.contains(member) && visibleParticipant(viewer, online(member))) visible.add(member);
        }
        return Set.copyOf(visible);
    }

    public dev.expertbridge.api.Multimedia.Access effectiveAudioInRoom(Player viewer, UUID member) {
        ActiveCall call = byMember.get(viewer.getUniqueId());
        return call != null && call.members.containsKey(member) ? voice.effectiveAudio(member, call.group) : null;
    }

    public boolean participantMicrophoneEnabled(Player viewer, UUID participant) {
        ActiveCall call = byMember.get(viewer.getUniqueId());
        return call != null && call.members.containsKey(participant) && visibleParticipant(viewer, online(participant))
                && voice.microphoneEnabled(participant, call.group);
    }

    public UUID videoChannel(Player player) {
        return voice.videoChannel(player.getUniqueId());
    }

    void panel(Player player) {
        if (!policy.openPanel(player)) status(player);
    }

    void startPersonal(Player sender, Player target) {
        if (!canStart(sender) || !canInvite(sender, target, false)) {
            return;
        }
        invite(sender, target, null);
    }

    void startGroup(Player organizer) {
        if (!canStart(organizer)) {
            return;
        }
        OpenAttempt attempt = open(organizer.getUniqueId(), Kind.GROUP);
        if (attempt.throttled()) {
            CALL_COOLDOWN.send(organizer);
            return;
        }
        ActiveCall call = attempt.call();
        if (call == null || !join(call, organizer)) {
            if (call != null) {
                finish(call, Outcome.FAILED);
            }
            CONNECT_FAILED.send(organizer);
            return;
        }
        GROUP_STARTED.send(organizer);
    }

    public boolean conversationCallActive(Player player, String conversation) {
        return policy.groupMember(conversation, player) && conversationCall(conversation) != null;
    }

    public boolean joinConversationCall(Player player, String conversation) {
        if (!policy.groupMember(conversation, player)) {
            NOT_MEMBER.send(player);
            return false;
        }
        ActiveCall call = conversationCall(conversation);
        if (call != null && call == byMember.get(player.getUniqueId())) return true;
        ActiveCall previous = byMember.get(player.getUniqueId());
        if (previous != null) {
            if (!eligible(player, true)) return false;
            UUID token = UUID.randomUUID();
            switches.put(player.getUniqueId(), new SwitchRequest(token.toString(), previous.id, conversation,
                    call == null ? null : call.id, Instant.now().plusSeconds(20)));
            boolean ru = player.locale().getLanguage().equals("ru");
            player.sendMessage(net.kyori.adventure.text.Component.text(ru ? "[Перейти в другой звонок]" : "[Switch to the other call]")
                    .clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/call switch " + token)));
            return false;
        }
        if (!canStart(player)) return false;
        if (call != null) {
            if (call.members.size() >= settings.maxParticipants()) {
                GROUP_FULL.send(player);
                return false;
            }
            if (!join(call, player)) return failedConversationConnection(player);
            broadcastForMember(call, JOINED, player.getUniqueId());
            return true;
        }
        var attempt = open(player.getUniqueId(), Kind.GROUP);
        if (attempt.throttled()) {
            CALL_COOLDOWN.send(player);
            return false;
        }
        call = attempt.call();
        if (call == null) return failedConversationConnection(player);
        call.conversation = conversation;
        if (!join(call, player)) {
            finish(call, Outcome.FAILED);
            return failedConversationConnection(player);
        }
        GROUP_STARTED.send(player);
        return true;
    }

    public String pendingSwitch(Player player) {
        UUID id = player.getUniqueId();
        var request = switches.get(id);
        if (request == null) return null;
        var current = byMember.get(id);
        if (current == null || !current.id.equals(request.from()) || !Instant.now().isBefore(request.expires())) {
            switches.remove(id, request);
            return null;
        }
        return request.token();
    }

    public void cancelSwitch(Player player, String token) {
        if (token != null && token.equals(pendingSwitch(player))) switches.remove(player.getUniqueId());
    }

    public void confirmSwitch(Player player, String token) {
        UUID id = player.getUniqueId();
        SwitchRequest request = switches.get(id);
        if (request == null || !request.token().equals(token) && !"confirm".equals(token)) return;
        switches.remove(id);
        ActiveCall old = byMember.get(id);
        if (!Instant.now().isBefore(request.expires()) || old == null || !old.id.equals(request.from())
                || !policy.groupMember(request.conversation(), player) || !eligible(player, true)) return;
        ActiveCall next = conversationCall(request.conversation());
        if (request.target() != null && (next == null || !next.id.equals(request.target()))) {
            CONNECT_FAILED.send(player);
            return;
        }
        boolean created = next == null;
        if (created) {
            OpenAttempt attempt = open(id, Kind.GROUP);
            if (attempt.call() == null) {
                (attempt.throttled() ? CALL_COOLDOWN : CONNECT_FAILED).send(player);
                return;
            }
            next = attempt.call();
            next.conversation = request.conversation();
        }
        if (next.members.containsKey(id) || next.members.size() >= settings.maxParticipants()) {
            if (created) finish(next, Outcome.FAILED);
            GROUP_FULL.send(player);
            return;
        }
        Membership oldMembership = old.members.get(id);
        boolean moved = false;
        try {
            moved = voice.move(id, old.group, next.group);
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.WARNING, "Could not switch voice group", error);
        }
        if (!moved) {
            if (created) finish(next, Outcome.FAILED);
            CONNECT_FAILED.send(player);
            return;
        }
        removeMember(old, id, false, false, Outcome.COMPLETED, null);
        next.members.put(id, new Membership(oldMembership.previousGroup(), false));
        next.everJoined.add(id);
        byMember.put(id, next);
        if (created) GROUP_STARTED.send(player);
        else broadcastForMember(next, JOINED, id);
    }

    private ActiveCall conversationCall(String conversation) {
        return calls.values().stream().filter(call -> conversation.equals(call.conversation)).findFirst().orElse(null);
    }

    private boolean failedConversationConnection(Player player) {
        CONNECT_FAILED.send(player);
        return false;
    }

    void inviteToGroup(Player sender, Player target) {
        ActiveCall call = organizedGroup(sender);
        if (call == null || !eligible(sender, true) || !canInvite(sender, target, true)) {
            return;
        }
        if (call.conversation != null && !policy.groupMember(call.conversation, target)) {
            NOT_MEMBER.send(sender);
            return;
        }
        long reserved = byInvitee.values().stream().filter(invite -> call.id.equals(invite.callId)).count();
        if (call.members.size() + reserved >= settings.maxParticipants()) {
            GROUP_FULL.send(sender);
            return;
        }
        invite(sender, target, call);
    }

    void accept(Player target, String token) {
        Invitation invitation = invitation(target, token);
        if (invitation == null) {
            return;
        }
        Player inviter = online(invitation.inviter);
        if (!eligible(target, true) || inviter == null || !eligible(inviter, false)
                || !inviter.canSee(target) || !target.canSee(inviter) || !policy.accepts(target, inviter, invitation.group())) {
            resolve(invitation, Outcome.CANCELLED, INVITATION_CANCELLED);
            return;
        }
        byInvitee.remove(invitation.invitee, invitation);
        policy.dismiss(target, invitation.id);
        if (invitation.group()) {
            ActiveCall call = calls.get(invitation.callId);
            if (call == null || call.members.size() >= settings.maxParticipants() || !join(call, target)) {
                record(invitation, Outcome.FAILED);
                CONNECT_FAILED.send(target);
                return;
            }
            broadcastForMember(call, JOINED, target.getUniqueId());
            return;
        }
        OpenAttempt attempt = open(invitation.inviter, Kind.PERSONAL);
        if (attempt.throttled()) {
            record(invitation, Outcome.FAILED);
            CALL_COOLDOWN.send(inviter);
            CALL_COOLDOWN.send(target);
            return;
        }
        ActiveCall call = attempt.call();
        if (call == null || !join(call, inviter) || !join(call, target)) {
            if (call != null) {
                finish(call, Outcome.FAILED);
                if (!call.everJoined.contains(invitation.invitee)) {
                    record(invitation, Outcome.FAILED);
                }
            } else {
                record(invitation, Outcome.FAILED);
            }
            CONNECT_FAILED.send(inviter);
            CONNECT_FAILED.send(target);
            return;
        }
        broadcast(call, CALL_STARTED);
    }

    void decline(Player target, String token) {
        Invitation invitation = invitation(target, token);
        if (invitation != null) {
            resolve(invitation, Outcome.DECLINED, INVITATION_DECLINED);
        }
    }

    /** Entry point for a verified Bridge gesture. The same live invitation checks apply as for /call. */
    public void handleAction(Player target, UUID invitation, boolean accept) {
        if (closed || !target.hasPermission(USER_PERMISSION)) {
            return;
        }
        if (accept) {
            accept(target, invitation.toString());
        } else {
            decline(target, invitation.toString());
        }
    }

    void cancel(Player sender, Player invitee) {
        UUID actor = sender.getUniqueId();
        Invitation result = invitee == null ? outgoingPersonal(actor) : byInvitee.get(invitee.getUniqueId());
        if (result == null || !actor.equals(result.inviter)) {
            NO_OUTGOING.send(sender);
            return;
        }
        resolve(result, Outcome.CANCELLED, INVITATION_CANCELLED);
    }

    void leave(Player player) {
        ActiveCall call = callOf(player);
        if (call != null) {
            removeMember(call, player.getUniqueId(), false, true, Outcome.COMPLETED, YOU_LEFT);
        }
    }

    void end(Player player) {
        ActiveCall call = callOf(player);
        if (call == null) {
            return;
        }
        if (call.kind == Kind.GROUP && !call.organizer.equals(player.getUniqueId())) {
            NOT_ORGANIZER.send(player);
            return;
        }
        finish(call, Outcome.COMPLETED);
    }

    void kick(Player sender, Player member) {
        ActiveCall call = organizedGroup(sender);
        if (call != null && eligible(sender, true) && isOtherMember(call, sender, member)) {
            removeMember(call, member.getUniqueId(), false, true, Outcome.COMPLETED, REMOVED);
        }
    }

    void transfer(Player sender, Player member) {
        ActiveCall call = organizedGroup(sender);
        if (call != null && eligible(sender, true) && isOtherMember(call, sender, member)) {
            call.organizer = member.getUniqueId();
            broadcastForMember(call, ORGANIZER, call.organizer);
        }
    }

    void status(Player player) {
        ActiveCall call = byMember.get(player.getUniqueId());
        if (call == null) {
            if (byInvitee.containsKey(player.getUniqueId()) || outgoingPersonal(player.getUniqueId()) != null) {
                BUSY.send(player);
            } else if (!available()) {
                disabledMessage().send(player);
            } else {
                NO_CALL.send(player);
            }
            return;
        }
        String participants = String.join(", ", room(player).participants().stream()
                .map(member -> member.name() + (member.organizer() ? " ★" : ""))
                .toList());
        STATUS.send(player, Duration.between(call.started, Instant.now()).toSeconds(), participants);
    }

    void adminStatus(CommandSender sender) {
        ADMIN_STATUS.send(sender, available(), calls.size(), byInvitee.size());
    }

    void adminList(CommandSender sender) {
        if (calls.isEmpty()) {
            NO_CALL.send(sender);
            return;
        }
        calls.values().stream().sorted(java.util.Comparator.comparing(call -> call.started)).forEach(call ->
                ADMIN_ROOM.send(sender, call.id, call.members.keySet().stream()
                        .map(this::online).filter(Objects::nonNull)
                        .filter(subject -> !(sender instanceof Player viewer) || visibleParticipant(viewer, subject))
                        .map(Player::getName).toList()));
    }

    void adminJoin(Player moderator, String target) {
        ActiveCall call = adminRoom(target);
        if (call == null) {
            NO_CALL.send(moderator);
            return;
        }
        if (!eligible(moderator, true)) return;
        if (byMember.containsKey(moderator.getUniqueId())) {
            BUSY.send(moderator);
            return;
        }
        call.members.keySet().forEach(id -> {
            Player member = online(id);
            if (member != null && visibleParticipant(member, moderator)) ADMIN_JOINING.send(member, moderator.getName());
        });
        if (join(call, moderator, true)) {
            plugin.getLogger().info("Call moderation join " + moderator.getUniqueId() + " " + call.id);
            status(moderator);
        } else {
            broadcast(call, ADMIN_JOIN_FAILED);
            ADMIN_JOIN_FAILED.send(moderator);
        }
    }

    void adminKick(CommandSender sender, String name) {
        Player member = plugin.getServer().getPlayerExact(name);
        ActiveCall call = member == null ? null : byMember.get(member.getUniqueId());
        if (call == null) {
            NO_CALL.send(sender);
            return;
        }
        removeMember(call, member.getUniqueId(), false, true, Outcome.CANCELLED, ADMIN_REMOVED);
        plugin.getLogger().info("Call moderation kick " + sender.getName() + " " + call.id + " " + member.getUniqueId());
        ADMIN_KICKED.send(sender, member.getName());
    }

    void adminEnd(CommandSender sender, String target) {
        ActiveCall call = adminRoom(target);
        if (call == null) {
            NO_CALL.send(sender);
            return;
        }
        broadcast(call, ADMIN_ENDED);
        finish(call, Outcome.CANCELLED);
        plugin.getLogger().info("Call moderation end " + sender.getName() + " " + call.id);
        ADMIN_ENDED.send(sender);
    }

    private ActiveCall adminRoom(String target) {
        Player player = plugin.getServer().getPlayerExact(target);
        if (player != null) return byMember.get(player.getUniqueId());
        try {
            return calls.get(UUID.fromString(target));
        } catch (IllegalArgumentException invalidId) {
            return null;
        }
    }

    List<String> adminTargets(boolean membersOnly) {
        var targets = new ArrayList<String>();
        byMember.keySet().stream().map(this::online).filter(Objects::nonNull)
                .map(Player::getName).forEach(targets::add);
        if (!membersOnly) calls.keySet().stream().map(UUID::toString).forEach(targets::add);
        return targets;
    }

    Player target(CommandSender sender, String name) {
        Player match = plugin.getServer().getPlayerExact(name);
        return match == null || (sender instanceof Player player && !player.canSee(match)) ? null : match;
    }

    List<String> visiblePlayers(CommandSender sender) {
        return plugin.getServer().getOnlinePlayers().stream()
                .filter(candidate -> !(sender instanceof Player player) || (!candidate.equals(player) && player.canSee(candidate)))
                .map(Player::getName)
                .toList();
    }

    private boolean canStart(Player who) {
        if (!eligible(who, true)) {
            return false;
        }
        UUID id = who.getUniqueId();
        if (busy(id)) {
            BUSY.send(who);
            return false;
        }
        return true;
    }

    private boolean busy(UUID player) {
        return byMember.containsKey(player) || byInvitee.containsKey(player) || outgoingPersonal(player) != null;
    }

    private boolean canInvite(Player inviter, Player target, boolean group) {
        if (target == null || inviter.equals(target) || !eligible(target, false) || !inviter.canSee(target)
                || !target.canSee(inviter) || !policy.accepts(target, inviter, group)) {
            TARGET_UNAVAILABLE.send(inviter);
            return false;
        }
        if (busy(target.getUniqueId())) {
            TARGET_BUSY.send(inviter);
            return false;
        }
        Instant last = lastInvite.get(inviter.getUniqueId());
        if (last != null && last.plusSeconds(settings.inviteCooldownSeconds()).isAfter(Instant.now())) {
            COOLDOWN.send(inviter);
            return false;
        }
        return true;
    }

    private boolean eligible(Player player, boolean notify) {
        CallMessages error = eligibilityError(player);
        if (error == null) {
            return true;
        }
        if (notify) {
            error.send(player);
        }
        return false;
    }

    private CallMessages eligibilityError(Player player) {
        return eligibilityError(player, true);
    }

    private CallMessages eligibilityError(Player player, boolean requiresConnection) {
        if (!available()) {
            return disabledMessage();
        }
        if (!player.hasPermission(USER_PERMISSION)) {
            return NO_PERMISSION;
        }
        if (policy.muted(player, settings.fullMuteIncludesCalls())) {
            return MUTED;
        }
        if (!voice.canJoin(player)) {
            return NO_GROUP_PERMISSION;
        }
        if (!requiresConnection) return null;
        UUID id = player.getUniqueId();
        VoiceState state = voice.state(id);
        if (!state.connected()) {
            return NO_CONNECTION;
        }
        Recovery unfinished = recoveries.get(id);
        return unfinished != null && unfinished.callGroup.equals(state.group()) ? BUSY : null;
    }

    private CallMessages disabledMessage() {
        return settings.enabled() ? UNAVAILABLE : DISABLED;
    }

    private void invite(Player inviter, Player target, ActiveCall call) {
        Instant sentAt = Instant.now();
        UUID sender = inviter.getUniqueId();
        UUID recipient = target.getUniqueId();
        Kind kind = call == null ? Kind.PERSONAL : Kind.GROUP;
        UUID callId = call == null ? null : call.id;
        Invitation invitation = new Invitation(UUID.randomUUID(), sender, recipient, callId, kind, sentAt,
                sentAt.plusSeconds(settings.inviteTimeoutSeconds()));
        byInvitee.put(recipient, invitation);
        lastInvite.put(sender, sentAt);
        CallMessages header = call == null ? INCOMING_PERSONAL : INCOMING_GROUP;
        CallMessages message = call == null ? PERSONAL_INVITATION : GROUP_INVITATION;
        if (!policy.toast(target, invitation.id, header.localized(target), message.localized(target, inviter.getName()).strip(),
                ACCEPT.localized(target), DECLINE.localized(target), settings.inviteTimeoutSeconds() * 1000)) {
            message.invite(target, inviter.getName(), invitation.id);
        }
        INVITED.send(inviter, target.getName());
    }

    private Invitation outgoingPersonal(UUID caller) {
        return byInvitee.values().stream()
                .filter(invitation -> !invitation.group() && invitation.inviter.equals(caller))
                .findFirst().orElse(null);
    }

    private Invitation invitation(Player target, String token) {
        Invitation invitation = byInvitee.get(target.getUniqueId());
        if (invitation == null || (token != null && !invitation.id.toString().equals(token))) {
            NO_INVITATION.send(target);
            return null;
        }
        if (!Instant.now().isBefore(invitation.expires)) {
            resolve(invitation, Outcome.MISSED, INVITATION_EXPIRED);
            return null;
        }
        return invitation;
    }

    private void resolve(Invitation invitation, Outcome outcome, CallMessages message) {
        if (!byInvitee.remove(invitation.invitee, invitation)) {
            return;
        }
        record(invitation, outcome);
        notify(invitation.inviter, message);
        Player target = online(invitation.invitee);
        if (target != null) {
            policy.dismiss(target, invitation.id);
            if (outcome == Outcome.MISSED) {
                MISSED.send(target, visibleName(target, invitation.inviter));
            } else {
                message.send(target);
            }
        }
    }

    private OpenAttempt open(UUID organizer, Kind kind) {
        if (!allocations.tryAcquire(organizer)) {
            return new OpenAttempt(null, true);
        }
        try {
            UUID group = voice.openGroup();
            if (group == null) {
                return new OpenAttempt(null, false);
            }
            ActiveCall call = new ActiveCall(organizer, kind, group);
            calls.put(call.id, call);
            try { voice.voiceMenu(group, nativeMenu(call)); }
            catch (LinkageError olderBridge) {
                // Calls still work with the previous Bridge API.
            }
            return new OpenAttempt(call, false);
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.WARNING, "Could not open a voice group", error);
            return new OpenAttempt(null, false);
        }
    }

    private dev.expertbridge.api.Multimedia.VoiceMenu nativeMenu(ActiveCall call) {
        return new dev.expertbridge.api.Multimedia.VoiceMenu() {
            @Override public String label() { return "Call " + call.id.toString().substring(0, 8); }

            @Override public boolean visible(UUID viewer) {
                Player player = online(viewer);
                if (player == null || calls.get(call.id) != call || !player.hasPermission(USER_PERMISSION)) return false;
                if (joined(viewer)) return true;
                boolean allowed = call.conversation != null && policy.groupMember(call.conversation, player);
                Invitation pending = byInvitee.get(viewer);
                allowed |= pending != null && call.id.equals(pending.callId) && Instant.now().isBefore(pending.expires);
                return allowed && call.members.keySet().stream().map(CallService.this::online)
                        .anyMatch(subject -> visibleParticipant(player, subject));
            }

            @Override public boolean joined(UUID viewer) { return byMember.get(viewer) == call; }

            @Override public boolean join(UUID viewer) {
                if (joined(viewer)) return true;
                Player player = online(viewer);
                if (player == null || !visible(viewer) || byMember.containsKey(viewer)) return false;
                Invitation pending = byInvitee.get(viewer);
                if (pending != null && call.id.equals(pending.callId)) accept(player, pending.id.toString());
                else if (call.conversation != null) joinConversationCall(player, call.conversation);
                return joined(viewer);
            }

            @Override public boolean leave(UUID viewer) {
                Player player = online(viewer);
                if (player == null || !joined(viewer)) return false;
                CallService.this.leave(player);
                return !joined(viewer);
            }
        };
    }

    private boolean join(ActiveCall call, Player player) {
        return join(call, player, false);
    }

    private boolean join(ActiveCall call, Player player, boolean moderator) {
        UUID id = player.getUniqueId();
        if (byMember.containsKey(id) || call.conversation != null && !policy.groupMember(call.conversation, player)) {
            return false;
        }
        VoiceState before = voice.state(id);
        if (!before.connected()) {
            return false;
        }
        try {
            if (!voice.join(id, call.group)) {
                return false;
            }
            recoveries.remove(id);
            call.members.put(id, new Membership(before.group(), moderator));
            call.everJoined.add(id);
            byMember.put(id, call);
            return true;
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.WARNING, "Could not join a voice group", error);
            restoreGroup(id, call.group, before.group(), false);
            return false;
        }
    }

    private ActiveCall callOf(Player who) {
        ActiveCall call = byMember.get(who.getUniqueId());
        if (call == null) {
            NO_CALL.send(who);
        }
        return call;
    }

    private ActiveCall organizedGroup(Player who) {
        ActiveCall call = byMember.get(who.getUniqueId());
        if (call == null || call.kind != Kind.GROUP) {
            GROUP_REQUIRED.send(who);
            return null;
        }
        if (!call.organizer.equals(who.getUniqueId())) {
            NOT_ORGANIZER.send(who);
            return null;
        }
        return call;
    }

    private boolean isOtherMember(ActiveCall call, Player sender, Player member) {
        if (member == null || sender.equals(member) || !call.members.containsKey(member.getUniqueId())) {
            NOT_MEMBER.send(sender);
            return false;
        }
        return true;
    }

    private void removeMember(ActiveCall call, UUID id, boolean reconnect, boolean restore, Outcome outcome, CallMessages message) {
        Membership member = call.members.remove(id);
        if (member == null) {
            return;
        }
        byMember.remove(id, call);
        call.links.remove(id);
        if (restore) {
            restoreGroup(id, call.group, member.previousGroup, reconnect);
        } else {
            voice.revoke(id, call.group);
        }
        if (message != null) {
            notify(id, message);
        }
        if (call.members.isEmpty() || call.kind == Kind.PERSONAL && !member.moderator()) {
            finish(call, outcome);
            return;
        }
        for (Invitation invitation : List.copyOf(byInvitee.values())) {
            if (call.id.equals(invitation.callId) && id.equals(invitation.inviter)) {
                resolve(invitation, Outcome.CANCELLED, INVITATION_CANCELLED);
            }
        }
        broadcastForMember(call, LEFT, id);
        if (call.organizer.equals(id)) {
            call.organizer = call.members.keySet().iterator().next();
            broadcastForMember(call, ORGANIZER, call.organizer);
        }
    }

    private void finish(ActiveCall call, Outcome outcome) {
        if (!calls.remove(call.id, call)) {
            return;
        }
        for (Map.Entry<UUID, Membership> entry : call.members.entrySet()) {
            UUID id = entry.getKey();
            byMember.remove(id, call);
            if (outcome == Outcome.DISCONNECTED && online(id) != null) lostVoice.put(id, Instant.now().plusSeconds(6));
            restoreGroup(id, call.group, entry.getValue().previousGroup, !voice.state(id).connected());
            notify(id, ENDED);
        }
        call.members.clear();
        for (Invitation invitation : List.copyOf(byInvitee.values())) {
            if (call.id.equals(invitation.callId)) {
                resolve(invitation, Outcome.CANCELLED, INVITATION_CANCELLED);
            }
        }
        if (!voice.closeGroup(call.group)) {
            retiredGroups.add(call.group);
        }
        if (!call.everJoined.isEmpty() || call.kind == Kind.GROUP) {
            policy.record(new CallHistoryEntry(call.id, call.kind, call.originalOrganizer, call.everJoined,
                    null, call.started, Instant.now(), outcome));
        }
    }

    private void record(Invitation invitation, Outcome outcome) {
        policy.record(new CallHistoryEntry(invitation.id, invitation.kind, invitation.inviter, Set.of(),
                invitation.invitee, invitation.sent, Instant.now(), outcome));
    }

    private void restoreGroup(UUID playerId, UUID callGroup, UUID previousGroup, boolean reconnect) {
        Player player = online(playerId);
        boolean canRestore = player != null && voice.canJoin(player);
        boolean restored = tryRestore(playerId, callGroup, previousGroup, canRestore, false);
        if (restored && !closed && !reconnect && player != null) {
            try {
                voice.returnToProximity(player, !policy.proximityMuted(player));
            } catch (RuntimeException error) {
                plugin.getLogger().log(Level.WARNING, "Could not restore proximity voice", error);
            }
        }
        if ((!restored || (reconnect && previousGroup != null)) && settings.reconnectSeconds() > 0) {
            recoveries.put(playerId, new Recovery(callGroup, previousGroup, reconnect,
                    Instant.now().plusSeconds(settings.reconnectSeconds())));
        }
    }

    private boolean tryRestore(UUID player, UUID callGroup, UUID previous, boolean allowed, boolean reconnect) {
        try {
            return voice.restore(player, callGroup, previous, allowed, reconnect);
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.WARNING, "Could not restore a previous voice group", error);
            return false;
        }
    }

    public void recheck() {
        if (closed) {
            return;
        }
        voice.tick(player -> !policy.proximityMuted(player));
        allocations.trim();
        if (calls.isEmpty() && byInvitee.isEmpty() && recoveries.isEmpty() && lostVoice.isEmpty() && retiredGroups.isEmpty() && lastInvite.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        if (!available()) {
            terminateAll(Outcome.CANCELLED);
        } else {
            for (Invitation invitation : List.copyOf(byInvitee.values())) {
                Player inviter = online(invitation.inviter);
                Player target = online(invitation.invitee);
                if (!now.isBefore(invitation.expires)) {
                    resolve(invitation, Outcome.MISSED, INVITATION_EXPIRED);
                } else if (inviter == null || target == null || !eligible(inviter, false) || !eligible(target, false)
                        || !inviter.canSee(target) || !target.canSee(inviter)
                        || !policy.accepts(target, inviter, invitation.group())) {
                    resolve(invitation, Outcome.CANCELLED, INVITATION_CANCELLED);
                }
            }
            for (Map.Entry<UUID, ActiveCall> entry : new ArrayList<>(byMember.entrySet())) {
                checkMember(entry.getKey(), entry.getValue(), now);
            }
        }
        recoveries.entrySet().removeIf(entry -> {
            Recovery recovery = entry.getValue();
            if (!now.isBefore(recovery.expires)) {
                return true;
            }
            Player player = online(entry.getKey());
            return player != null && voice.state(entry.getKey()).connected()
                    && tryRestore(entry.getKey(), recovery.callGroup, recovery.previousGroup,
                    voice.canJoin(player), recovery.reconnect);
        });
        retiredGroups.removeIf(voice::closeGroup);
        lostVoice.values().removeIf(until -> !now.isBefore(until));
        lastInvite.values().removeIf(when -> !now.isBefore(when.plusSeconds(settings.inviteCooldownSeconds())));
    }

    private void checkMember(UUID id, ActiveCall call, Instant now) {
        if (!call.members.containsKey(id)) {
            return;
        }
        Player player = online(id);
        if (player == null) {
            removeMember(call, id, true, true, Outcome.DISCONNECTED, null);
        } else if (call.conversation != null && !policy.groupMember(call.conversation, player)) {
            removeMember(call, id, false, true, Outcome.CANCELLED, YOU_LEFT);
        } else {
            CallMessages reason = eligibilityError(player, false);
            if (reason != null) {
                removeMember(call, id, false, true, Outcome.CANCELLED, reason);
            } else {
                checkVoiceLink(player, call, now);
            }
        }
    }

    private void checkVoiceLink(Player player, ActiveCall call, Instant now) {
        UUID id = player.getUniqueId();
        VoiceState state = voice.state(id);
        Link link = call.links.get(id);
        if (state.connected() && !call.group.equals(state.group())) {
            if (state.group() != null || link == null || link.state() != LinkState.RECONNECTING) {
                removeMember(call, id, false, false, Outcome.COMPLETED, YOU_LEFT);
                return;
            }
            try {
                if (voice.join(id, call.group)) state = voice.state(id);
            } catch (RuntimeException error) {
                plugin.getLogger().log(Level.WARNING, "Could not rejoin the call after voice transport recovery", error);
                lostVoice.put(id, now.plusSeconds(6));
                removeMember(call, id, true, true, Outcome.DISCONNECTED, NO_CONNECTION);
                return;
            }
        }
        boolean ready = state.connected() && call.group.equals(state.group()) && voice.transportReady(id);
        if (ready) {
            if (link == null || link.state() != LinkState.CONNECTED) call.links.put(id, Link.CONNECTED);
            return;
        }
        if (link == null || link.state() == LinkState.CONNECTED) {
            call.links.put(id, new Link(link == null ? LinkState.CONNECTING : LinkState.RECONNECTING, now.plus(VOICE_TIMEOUT)));
        } else if (!now.isBefore(link.deadline())) {
            lostVoice.put(id, now.plusSeconds(6));
            removeMember(call, id, true, true, Outcome.DISCONNECTED, NO_CONNECTION);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        lostVoice.remove(id);
        switches.remove(id);
        ActiveCall call = byMember.get(id);
        if (call != null) {
            removeMember(call, id, true, true, Outcome.DISCONNECTED, null);
        }
        for (Invitation invitation : List.copyOf(byInvitee.values())) {
            if (id.equals(invitation.inviter) || id.equals(invitation.invitee)) {
                resolve(invitation, Outcome.DISCONNECTED, INVITATION_CANCELLED);
            }
        }
        lastInvite.remove(id);
    }

    private void terminateAll(Outcome outcome) {
        for (ActiveCall call : List.copyOf(calls.values())) {
            finish(call, outcome);
        }
        for (Invitation invitation : List.copyOf(byInvitee.values())) {
            resolve(invitation, outcome, INVITATION_CANCELLED);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        ticker.cancel();
        terminateAll(Outcome.CANCELLED);
        retiredGroups.removeIf(voice::closeGroup);
        if (!retiredGroups.isEmpty()) {
            plugin.getLogger().warning("The voice provider refused to remove " + retiredGroups.size() + " expert call group(s).");
        }
        voice.close();
        recoveries.clear();
        lostVoice.clear();
    }

    private Player online(UUID id) {
        return plugin.getServer().getPlayer(id);
    }

    private void notify(UUID target, CallMessages message) {
        Player player = online(target);
        if (player != null) {
            message.send(player);
        }
    }

    private void broadcast(ActiveCall call, CallMessages message) {
        call.members.keySet().forEach(member -> notify(member, message));
    }

    private void broadcastForMember(ActiveCall call, CallMessages message, UUID subject) {
        Player player = online(subject);
        for (UUID id : call.members.keySet()) {
            Player recipient = online(id);
            if (recipient != null && visibleParticipant(recipient, player)) {
                message.send(recipient, player.getName());
            }
        }
    }

    private String visibleName(Player viewer, UUID subject) {
        Player player = online(subject);
        return visibleParticipant(viewer, player) ? player.getName() : UNKNOWN_MEMBER.localized(viewer);
    }

    private boolean visibleParticipant(Player viewer, Player subject) {
        return subject != null && (viewer.equals(subject) || policy.visible(viewer, subject)
                && (subject.getGameMode() != org.bukkit.GameMode.SPECTATOR || viewer.getGameMode() == org.bukkit.GameMode.SPECTATOR));
    }

    private static final class ActiveCall {
        final UUID id = UUID.randomUUID();
        final Kind kind;
        final UUID group;
        final UUID originalOrganizer;
        final Instant started = Instant.now();
        final Map<UUID, Membership> members = new LinkedHashMap<>();
        final Map<UUID, Link> links = new HashMap<>();
        final Set<UUID> everJoined = new HashSet<>();
        String conversation;
        UUID organizer;

        ActiveCall(UUID organizer, Kind kind, UUID group) {
            this.originalOrganizer = organizer;
            this.organizer = organizer;
            this.kind = kind;
            this.group = group;
        }
    }

    private record Invitation(UUID id, UUID inviter, UUID invitee, UUID callId, Kind kind, Instant sent, Instant expires) {
        boolean group() {
            return kind == Kind.GROUP;
        }
    }

    private record Membership(UUID previousGroup, boolean moderator) {
    }

    private record Link(LinkState state, Instant deadline) {
        static final Link CONNECTED = new Link(LinkState.CONNECTED, null);
    }

    private record SwitchRequest(String token, UUID from, String conversation, UUID target, Instant expires) {}

    private record Recovery(UUID callGroup, UUID previousGroup, boolean reconnect, Instant expires) {
    }

    private record OpenAttempt(ActiveCall call, boolean throttled) {
    }
}

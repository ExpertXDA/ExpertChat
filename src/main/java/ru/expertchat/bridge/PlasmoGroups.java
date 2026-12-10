package ru.expertchat.bridge;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/** Optional integration through the add-on's public catalogue and Bukkit commands. */
final class PlasmoGroups {
    enum Status { READY, COMMANDS_ONLY, OFFLINE }
    record Row(UUID id, String label, boolean current, boolean restricted) {}
    record Catalogue(Status status, List<Row> rows) {}

    Catalogue catalogue(Player player) {
        var plugins = Bukkit.getPluginManager();
        var addon = plugins.getPlugin("pv-addon-groups");
        if (addon == null || !addon.isEnabled() || !plugins.isPluginEnabled("PlasmoVoice")) {
            return new Catalogue(Status.OFFLINE, List.of());
        }
        try {
            Api api = Api.from(addon.getClass().getClassLoader());
            return new Catalogue(Status.READY, api.visible(player));
        } catch (ReflectiveOperationException | LinkageError incompatible) {
            return new Catalogue(Status.COMMANDS_ONLY, List.of());
        }
    }

    boolean join(Player player, UUID room) {
        return room != null && catalogue(player).rows().stream().anyMatch(row -> row.id().equals(room) && !row.current())
                && player.performCommand("groups join " + room);
    }

    private record Api(Object instance, Method groups, Method current, Method invites, Method groupId, Method name,
                       Method password, Method permissions, Method banned, Method deleted, Method invitedGroup,
                       Object serverLib, Method playerById, Method permitted, Method permitsGroup) {
        static Api from(ClassLoader loader) throws ReflectiveOperationException {
            String pkg = "su.plo.voice.groups.api.";
            Class<?> api = Class.forName(pkg + "GroupsApi", false, loader);
            Class<?> group = Class.forName(pkg + "Group", false, loader);
            Class<?> invite = Class.forName(pkg + "GroupInvite", false, loader);
            Class<?> commandSource = Class.forName("su.plo.slib.api.command.McCommandSource", false, loader);
            Class<?> paperLib = Class.forName("su.plo.slib.paper.PaperServerLib", false, loader);
            return new Api(api.getMethod("instance").invoke(null), api.getMethod("getGroups"),
                    api.getMethod("getPlayerGroup", UUID.class), api.getMethod("getPlayerInvites", UUID.class),
                    group.getMethod("getId"), group.getMethod("getName"), group.getMethod("getPassword"),
                    group.getMethod("getPermissionsFilter"), group.getMethod("isBanned", UUID.class),
                    group.getMethod("isDeleted"), invite.getMethod("getGroupId"), paperLib.getField("instance").get(null),
                    paperLib.getMethod("getPlayerById", UUID.class), commandSource.getMethod("hasPermission", String.class),
                    group.getMethod("hasPermission", commandSource));
        }

        List<Row> visible(Player viewer) throws ReflectiveOperationException {
            UUID viewerId = viewer.getUniqueId();
            if (serverLib == null) return List.of();
            Object source = playerById.invoke(serverLib, viewerId);
            if (source == null || !hasPermission(source, "pv.addon.groups.*")
                    && (!hasPermission(source, "pv.addon.groups.command") || !hasPermission(source, "pv.addon.groups.browse"))) {
                return List.of();
            }
            Object memberOf = current.invoke(instance, viewerId);
            UUID active = memberOf == null ? null : (UUID) groupId.invoke(memberOf);
            Set<UUID> pending = new HashSet<>();
            for (Object invite : (Collection<?>) invites.invoke(instance, viewerId)) {
                pending.add((UUID) invitedGroup.invoke(invite));
            }
            List<Row> result = new ArrayList<>();
            for (Object entry : (Collection<?>) groups.invoke(instance)) {
                if (Boolean.TRUE.equals(deleted.invoke(entry)) || Boolean.TRUE.equals(banned.invoke(entry, viewerId))) continue;
                UUID id = (UUID) groupId.invoke(entry);
                boolean current = id.equals(active);
                boolean protectedByPassword = password.invoke(entry) != null;
                var required = (Collection<?>) permissions.invoke(entry);
                boolean restricted = protectedByPassword || !required.isEmpty();
                if (!current && !pending.contains(id)
                        && (protectedByPassword || !Boolean.TRUE.equals(permitsGroup.invoke(entry, source)))) continue;
                Object rawName = name.invoke(entry);
                String label = rawName instanceof String value ? value.replaceAll("\\p{C}", "").strip() : "";
                if (label.isEmpty()) label = id.toString().substring(0, 8);
                result.add(new Row(id, Dev38MessengerLayout.limit(label, 48), current, restricted));
                if (result.size() == 64) break;
            }
            return List.copyOf(result);
        }

        private boolean hasPermission(Object source, String permission) throws ReflectiveOperationException {
            return Boolean.TRUE.equals(permitted.invoke(source, permission));
        }
    }
}

package ru.expertchat.voice;

import org.bukkit.configuration.file.YamlConfiguration;

record CallSettings(boolean enabled, int inviteTimeoutSeconds, int maxParticipants, int inviteCooldownSeconds,
                    int playerAllocationCapacity, int playerAllocationRefillSeconds,
                    int globalAllocationCapacity, int globalAllocationRefillSeconds,
                    int reconnectSeconds, boolean fullMuteIncludesCalls) {
    static final CallSettings DEFAULT = new CallSettings(true, 30, 8, 2, 1, 10, 20, 1, 120, true);

    static CallSettings read(YamlConfiguration yaml) {
        return new CallSettings(
                flag(yaml, "enabled", DEFAULT.enabled),
                whole(yaml, "invite-timeout-seconds", DEFAULT.inviteTimeoutSeconds, 5, 120),
                whole(yaml, "max-group-participants", DEFAULT.maxParticipants, 2, 32),
                whole(yaml, "invite-cooldown-seconds", DEFAULT.inviteCooldownSeconds, 0, 60),
                whole(yaml, "player-allocation-capacity", DEFAULT.playerAllocationCapacity, 1, 10),
                whole(yaml, "player-allocation-refill-seconds", DEFAULT.playerAllocationRefillSeconds, 1, 3600),
                whole(yaml, "global-allocation-capacity", DEFAULT.globalAllocationCapacity, 1, 1000),
                whole(yaml, "global-allocation-refill-seconds", DEFAULT.globalAllocationRefillSeconds, 1, 3600),
                whole(yaml, "restore-on-reconnect-seconds", DEFAULT.reconnectSeconds, 0, 300),
                flag(yaml, "full-mute-includes-calls", DEFAULT.fullMuteIncludesCalls));
    }

    private static boolean flag(YamlConfiguration yaml, String key, boolean fallback) {
        if (yaml.contains(key) && !yaml.isBoolean(key)) {
            throw new IllegalArgumentException(key + " must be true or false");
        }
        return yaml.getBoolean(key, fallback);
    }

    private static int whole(YamlConfiguration yaml, String key, int fallback, int min, int max) {
        int value = yaml.getInt(key, fallback);
        if (yaml.contains(key) && (!yaml.isInt(key) || value < min || value > max)) {
            throw new IllegalArgumentException(key + " must be a whole number between " + min + " and " + max);
        }
        return value;
    }
}

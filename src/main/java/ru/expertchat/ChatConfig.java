package ru.expertchat;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import ru.expertchat.api.ExpertChatApi.Channel;
import ru.expertchat.api.ExpertChatApi.Content;
import ru.expertchat.api.ExpertChatApi.Scope;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

record ChatConfig(ConfigurationSection settings, Map<String, Channel> channels, String defaultChannel,
                  String globalChannel, Map<String, String> formats, String nicknameHover, String nicknameClick,
                  List<FormatRule> formatRules, Map<String, String> messages, Set<Content> directAttachments) {
    record FormatRule(int priority, String player, String channel, String permission, String group, String template) {}

    static ChatConfig load(Path dir) throws Exception {
        ConfigurationSection base = read(dir, "config.yml");
        ConfigurationSection channelFile = read(dir, "channels.yml");
        ConfigurationSection channelRoot = requiredSection(channelFile, "channels");
        ConfigurationSection formatFile = read(dir, "formats.yml");
        Map<String, String> formats = strings(requiredSection(formatFile, "formats"));
        useCurrentFactoryFormats(formats);
        for (String required : List.of("local", "global", "private", "system")) {
            if (!formats.containsKey(required)) {
                throw new IllegalArgumentException("formats.yml: " + required);
            }
        }
        Map<String, Channel> channels = new LinkedHashMap<>();
        for (String id : channelRoot.getKeys(false)) {
            ConfigurationSection section = requiredSection(channelRoot, id);
            if (!section.getBoolean("enabled", true)) {
                continue;
            }
            Map<String, Double> radii = new HashMap<>();
            ConfigurationSection worldRadii = section.getConfigurationSection("world-radius");
            if (worldRadii != null) {
                for (String world : worldRadii.getKeys(false)) {
                    radii.put(world, worldRadii.getDouble(world, -1));
                }
            }
            Set<Content> attachments = attachments(section, "attachments");
            Channel channel = new Channel(id, section.getString("name", id), section.getString("symbol", ""),
                    Scope.valueOf(section.getString("scope", "SERVER").toUpperCase(Locale.ROOT)),
                    section.getString("format", id), section.getDouble("radius", 100), radii,
                    Set.copyOf(section.getStringList("worlds")), section.getString("permissions.send", ""),
                    section.getString("permissions.read", ""), section.getString("permissions.history", ""),
                    attachments, section.getInt("cooldown"), section.getInt("slowmode"), section.getBoolean("notifications"));
            validateChannel(channel);
            if (!formats.containsKey(channel.format())) {
                throw new IllegalArgumentException("Channel " + id + " has an unknown format " + channel.format());
            }
            channels.put(id, channel);
        }
        String defaultChannel = channelFile.getString("default-channel", "local");
        String globalChannel = channelFile.getString("global-channel", "global");
        if (!channels.containsKey(defaultChannel) || !channels.containsKey(globalChannel)
                || defaultChannel.equals(globalChannel) || channels.get(globalChannel).symbol().isBlank()) {
            throw new IllegalArgumentException("default-channel and global-channel must be enabled and distinct; global needs a symbol");
        }
        List<FormatRule> rules = new ArrayList<>();
        for (Map<?, ?> raw : formatFile.getMapList("overrides")) {
            Object priority = raw.get("priority");
            String template = field(raw, "message");
            if (template.isBlank() || (priority != null && !(priority instanceof Number))) {
                throw new IllegalArgumentException("Invalid entry in formats.yml overrides");
            }
            rules.add(new FormatRule(priority == null ? 0 : ((Number) priority).intValue(), field(raw, "player"),
                    field(raw, "channel"), field(raw, "permission"), field(raw, "group"), template));
        }
        rules.sort(java.util.Comparator.comparingInt(FormatRule::priority).reversed());
        requireRange(base, "chat.max-length", 1, 2000);
        requireRange(base, "chat.history-page-size", 1, 50);
        requireRange(base, "moderation.spam-seconds", 0, 3600);
        requireRange(base, "moderation.repeated-seconds", 0, 3600);
        requireRange(base, "moderation.caps-min-letters", 0, 2000);
        requireRange(base, "moderation.caps-max-percent", 0, 100);
        requireRange(base, "cards.ttl-minutes", 1, 10080);
        requireRange(base, "cards.cooldown-seconds", 0, 3600);
        String locale = base.getString("locale", "ru_RU");
        if (!Set.of("ru_RU", "en_US").contains(locale)) {
            throw new IllegalArgumentException("Unknown locale " + locale);
        }
        Set<Content> direct = base.contains("direct.attachments") ? attachments(base, "direct.attachments") : EnumSet.allOf(Content.class);
        return new ChatConfig(base, java.util.Collections.unmodifiableMap(channels), defaultChannel, globalChannel,
                Map.copyOf(formats), formatFile.getString("nickname.hover", ""), formatFile.getString("nickname.suggest-command", ""),
                List.copyOf(rules), Map.copyOf(strings(read(dir, "lang/" + locale + ".yml"))), Set.copyOf(direct));
    }

    private static void useCurrentFactoryFormats(Map<String, String> formats) throws java.io.IOException {
        try (var source = ChatConfig.class.getResourceAsStream("/formats.yml")) {
            var defaults = YamlConfiguration.loadConfiguration(new InputStreamReader(source, StandardCharsets.UTF_8));
            String local = defaults.getString("formats.local");
            String global = defaults.getString("formats.global");
            formats.replace("local", "<green>[Л]</green> {prefix}{player}{suffix}<gray>: </gray>{message}", local);
            formats.replace("global", "<aqua>[Г]</aqua> {prefix}{player}{suffix}<gray>: </gray>{message}", global);
            formats.replace("local", local.replace("[L]", "[Локал]"), local);
            formats.replace("global", global.replace("[G]", "[Глобал]"), global);
        }
    }

    private static Set<Content> attachments(ConfigurationSection section, String key) {
        Set<Content> result = EnumSet.noneOf(Content.class);
        if (section.contains(key) && !section.isList(key)) {
            throw new IllegalArgumentException(key + " must be a list of attachment types");
        }
        section.getStringList(key).forEach(value -> result.add(Content.valueOf(value.toUpperCase(Locale.ROOT))));
        return result;
    }

    static void validateChannel(Channel channel) {
        if (!channel.id().matches("[a-z][a-z0-9_-]{0,31}") || channel.label().isBlank()
                || channel.symbol().length() > 8 || channel.symbol().contains("\\")
                || !validRadius(channel.radius()) || channel.worldRadius().values().stream().anyMatch(radius -> !validRadius(radius))
                || channel.cooldownSeconds() < 0 || channel.slowmodeSeconds() < 0
                || channel.cooldownSeconds() > 86400 || channel.slowmodeSeconds() > 86400
                || (channel.scope() == Scope.PERMISSION && channel.readPermission().isBlank())) {
            throw new IllegalArgumentException("Invalid channel " + channel.id());
        }
    }

    private static boolean validRadius(double radius) { return Double.isFinite(radius) && radius >= 0 && radius <= 30_000_000; }

    static YamlConfiguration read(Path dir, String file) throws Exception {
        YamlConfiguration configuration = new YamlConfiguration();
        configuration.load(dir.resolve(file).toFile());
        return configuration;
    }

    private static String field(Map<?, ?> raw, String key) {
        Object value = raw.get(key);
        return value == null ? "" : value.toString();
    }

    private static Map<String, String> strings(ConfigurationSection section) {
        Map<String, String> values = new HashMap<>();
        section.getKeys(false).forEach(key -> {
            if (!section.isString(key)) {
                throw new IllegalArgumentException("Expected text for " + key);
            }
            values.put(key, section.getString(key));
        });
        return values;
    }

    private static ConfigurationSection requiredSection(ConfigurationSection parent, String key) {
        ConfigurationSection section = parent.getConfigurationSection(key);
        if (section == null) {
            throw new IllegalArgumentException("Missing section " + key);
        }
        return section;
    }

    private static void requireRange(ConfigurationSection section, String key, int min, int max) {
        int value = section.getInt(key, -1);
        if (value < min || value > max) {
            throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
        }
    }

    void tell(CommandSender target, String key, String... args) {
        target.sendMessage(text(key, args));
    }

    Component text(String key, String... args) {
        TagResolver.Builder tags = TagResolver.builder();
        for (int i = 0; i < args.length; i++) {
            tags.resolver(Placeholder.unparsed("arg" + (i + 1), args[i]));
        }
        return MiniMessage.miniMessage().deserialize(messages.getOrDefault(key, key), tags.build());
    }
}

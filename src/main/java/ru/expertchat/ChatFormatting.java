package ru.expertchat;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.minimessage.tag.standard.StandardTags;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import ru.expertchat.api.ExpertChatApi.Channel;
import ru.expertchat.api.ExpertChatApi.FormatProvider;
import ru.expertchat.api.ExpertChatApi.Metadata;

import java.util.List;
import java.util.Locale;
import java.util.logging.Logger;
import java.util.regex.Pattern;

final class ChatFormatting {
    private static final MiniMessage TRUSTED = MiniMessage.miniMessage();
    private static final MiniMessage PLAYER_TEXT = MiniMessage.builder().tags(TagResolver.resolver(
            StandardTags.color(), StandardTags.decorations(), StandardTags.gradient(), StandardTags.reset())).build();
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.builder().character('&').hexColors().build();
    private static final Pattern LEGACY_COLOR = Pattern.compile("(?i)&(#[0-9a-f]{6}|[0-9a-fklmnor])");
    private static final Pattern PAPI = Pattern.compile("%[a-zA-Z0-9_:.-]{1,100}%");
    private static final String[] COLORS = {
            "black", "dark_blue", "dark_green", "dark_aqua", "dark_red", "dark_purple", "gold", "gray",
            "dark_gray", "blue", "green", "aqua", "red", "light_purple", "yellow", "white"
    };
    private final Logger logger;

    ChatFormatting(Logger logger) { this.logger = logger; }

    Component playerInput(Player author, String text) {
        return author.hasPermission("expertchat.format") ? PLAYER_TEXT.deserialize(legacyTags(text)) : Component.text(text);
    }

    Component template(ChatConfig config, Channel channel, Player author, Player peer,
                       List<FormatProvider> providers, Component body) {
        Metadata metadata = author == null ? new Metadata(Component.empty(), Component.empty(), "") : metadata(config, author, providers);
        Component name = author == null ? config.text("system-name")
                : name(config, author.getName());
        String format = author == null ? "system" : peer == null ? channel.format() : "private";
        String template = config.formats().getOrDefault(format, config.formats().get("global"));
        if (author != null) {
            for (ChatConfig.FormatRule rule : config.formatRules()) {
                if ((!rule.player().isEmpty() && !rule.player().equalsIgnoreCase(author.getName())
                        && !rule.player().equalsIgnoreCase(author.getUniqueId().toString()))
                        || (!rule.channel().isEmpty() && !rule.channel().equals(peer == null ? channel.id() : "private"))
                        || (!rule.group().isEmpty() && !rule.group().equalsIgnoreCase(metadata.group()))
                        || (!rule.permission().isEmpty() && !author.hasPermission(rule.permission()))) {
                    continue;
                }
                template = rule.template();
                break;
            }
        }
        String[] placeholders = {"prefix", "player", "suffix", "sender", "receiver", "channel", "message"};
        for (String placeholder : placeholders) {
            template = template.replace("{" + placeholder + "}", "<" + placeholder + ">");
        }
        TagResolver.Builder resolver = TagResolver.builder().resolvers(
                Placeholder.component("prefix", metadata.prefix()), Placeholder.component("suffix", metadata.suffix()),
                Placeholder.component("player", name), Placeholder.component("sender", name),
                Placeholder.component("receiver", peer == null ? Component.empty() : name(config, peer.getName())),
                Placeholder.unparsed("channel", channel == null ? "" : channel.label()), Placeholder.component("message", body)
        );
        if (author != null && config.settings().getBoolean("integrations.placeholderapi")) {
            template = placeholders(author, template, resolver);
        }
        resolver.resolver(TagResolver.resolver("channel_suggest", (arguments, context) -> Tag.styling(style -> {
            if (channel != null && !channel.symbol().isEmpty()) style.clickEvent(ClickEvent.suggestCommand(channel.symbol() + " "));
        })));
        return TRUSTED.deserialize(legacyTags(template), resolver.build());
    }

    Component name(ChatConfig config, String name) {
        Component result = Component.text(name);
        if (!config.nicknameHover().isEmpty()) {
            result = result.hoverEvent(TRUSTED.deserialize(config.nicknameHover().replace("{name}", "<name>"), Placeholder.unparsed("name", name)));
        }
        if (!config.nicknameClick().isEmpty() && name.matches("[a-zA-Z0-9_]{1,16}")) {
            result = result.clickEvent(ClickEvent.suggestCommand(config.nicknameClick().replace("{name}", name)));
        }
        return result;
    }

    private Metadata metadata(ChatConfig config, Player author, List<FormatProvider> providers) {
        Metadata metadata = new Metadata(Component.empty(), Component.empty(), "");
        if (config.settings().getBoolean("integrations.luckperms") && Bukkit.getPluginManager().isPluginEnabled("LuckPerms")) {
            try {
                metadata = LuckPermsMetadata.read(author);
            } catch (RuntimeException | LinkageError failure) {
                logger.fine("LuckPerms metadata unavailable: " + failure.getClass().getSimpleName());
            }
        } else if (config.settings().getBoolean("integrations.vault") && Bukkit.getPluginManager().isPluginEnabled("Vault")) {
            metadata = vault(author, metadata);
        }
        for (FormatProvider provider : List.copyOf(providers)) {
            try {
                Metadata supplied = provider.provide(author, metadata);
                if (supplied != null && supplied.prefix() != null && supplied.suffix() != null && supplied.group() != null) {
                    metadata = supplied;
                }
            } catch (RuntimeException failure) {
                logger.warning("ExpertChat format provider failed: " + failure.getClass().getSimpleName());
            }
        }
        return metadata;
    }

    private String placeholders(Player author, String template, TagResolver.Builder resolver) {
        Plugin plugin = Bukkit.getPluginManager().getPlugin("PlaceholderAPI");
        if (plugin == null || !plugin.isEnabled() || !PAPI.matcher(template).find()) {
            return template;
        }
        try {
            Class<?> type = plugin.getClass().getClassLoader().loadClass("me.clip.placeholderapi.PlaceholderAPI");
            var method = type.getMethod("setPlaceholders", OfflinePlayer.class, String.class);
            var matches = PAPI.matcher(template);
            StringBuilder result = new StringBuilder();
            int index = 0;
            while (matches.find()) {
                try {
                    String replacement = (String) method.invoke(null, author, matches.group());
                    String tag = "expertpapi" + index++;
                    resolver.resolver(Placeholder.unparsed(tag, replacement == null ? "" : replacement));
                    matches.appendReplacement(result, "<" + tag + ">");
                } catch (ReflectiveOperationException failure) {
                    matches.appendReplacement(result, java.util.regex.Matcher.quoteReplacement(matches.group()));
                }
            }
            return matches.appendTail(result).toString();
        } catch (ReflectiveOperationException | LinkageError failure) {
            logger.fine("PlaceholderAPI unavailable: " + failure.getClass().getSimpleName());
            return template;
        }
    }

    private Metadata vault(Player author, Metadata fallback) {
        try {
            Class<?> chat = Bukkit.getPluginManager().getPlugin("Vault").getClass().getClassLoader().loadClass("net.milkbowl.vault.chat.Chat");
            Object provider = Bukkit.getServicesManager().load(chat);
            if (provider == null) {
                return fallback;
            }
            String prefix = (String) chat.getMethod("getPlayerPrefix", Player.class).invoke(provider, author);
            String suffix = (String) chat.getMethod("getPlayerSuffix", Player.class).invoke(provider, author);
            return new Metadata(legacy(prefix), legacy(suffix), "");
        } catch (ReflectiveOperationException | LinkageError failure) {
            logger.fine("Vault chat unavailable: " + failure.getClass().getSimpleName());
            return fallback;
        }
    }

    private static Component legacy(String value) {
        return value == null ? Component.empty() : LEGACY.deserialize(value.replace('§', '&'));
    }

    private static String legacyTags(String text) {
        return LEGACY_COLOR.matcher(text).replaceAll(match -> {
            String code = match.group(1).toLowerCase(Locale.ROOT);
            int color = code.length() == 1 ? Character.digit(code.charAt(0), 16) : -1;
            if (color >= 0) {
                return "<reset><" + COLORS[color] + ">";
            }
            if (code.startsWith("#")) {
                return "<reset><" + code + ">";
            }
            return switch (code) {
                case "k" -> "<obfuscated>";
                case "l" -> "<bold>";
                case "m" -> "<strikethrough>";
                case "n" -> "<underlined>";
                case "o" -> "<italic>";
                default -> "<reset>";
            };
        });
    }

    private static final class LuckPermsMetadata {
        private static Metadata read(Player player) {
            var api = Bukkit.getServicesManager().load(net.luckperms.api.LuckPerms.class);
            if (api == null) {
                return new Metadata(Component.empty(), Component.empty(), "");
            }
            var adapter = api.getPlayerAdapter(Player.class);
            var user = adapter.getUser(player);
            var meta = user.getCachedData().getMetaData(adapter.getQueryOptions(player));
            return new Metadata(legacy(meta.getPrefix()), legacy(meta.getSuffix()), meta.getPrimaryGroup());
        }
    }
}

package ru.expertchat;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatFormatDefaultsTest {
    @TempDir Path directory;

    @Test void upgradesFactoryTemplatesAndPreservesCustomFormatting() throws Exception {
        Files.createDirectory(directory.resolve("lang"));
        for (String file : List.of("config.yml", "formats.yml", "channels.yml", "lang/ru_RU.yml")) {
            try (var source = getClass().getResourceAsStream("/" + file)) {
                Files.copy(source, directory.resolve(file));
            }
        }
        var original = ChatConfig.load(directory);
        assertTrue(original.formats().get("local").contains("[L]"));
        assertTrue(original.formats().get("global").contains("<channel_suggest><#C9B5FF>[G]"));

        String custom = "<gold>{player}</gold> {message}";
        var file = directory.resolve("formats.yml").toFile();
        var previous = YamlConfiguration.loadConfiguration(file);
        previous.set("formats.local", "<green>[Л]</green> {prefix}{player}{suffix}<gray>: </gray>{message}");
        previous.set("formats.global", custom);
        previous.save(file);

        var upgraded = ChatConfig.load(directory);
        assertEquals(original.formats().get("local"), upgraded.formats().get("local"));
        assertEquals(custom, upgraded.formats().get("global"));

        previous.set("formats.local", original.formats().get("local").replace("[L]", "[Локал]"));
        previous.set("formats.global", original.formats().get("global").replace("[G]", "[Глобал]"));
        previous.save(file);
        assertEquals(original.formats(), ChatConfig.load(directory).formats());
    }
}

package ru.expertchat.bridge;

import dev.expertbridge.api.ExpertBridgeApi;
import dev.expertbridge.api.PreparedResourceBundle;
import dev.expertbridge.api.UiPresentation;
import dev.expertbridge.api.Uis;
import dev.expertbridge.api.Visuals;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.logging.Level;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class AuroraAssets {
    private static final String NAMESPACE = Dev38Messenger.NAMESPACE;
    private static final List<String> FONTS = List.of("regular", "medium", "semibold", "bold");
    private final Uis uis;
    private final Visuals visuals;
    private volatile PreparedResourceBundle fonts;

    AuroraAssets(JavaPlugin plugin, ExpertBridgeApi api, Uis uis) {
        this.uis = uis;
        this.visuals = visuals(api);
        if (visuals != null) plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                fonts = visuals.prepareResourceBundle(fontArchive());
            } catch (IOException | RuntimeException failure) {
                plugin.getLogger().log(Level.WARNING, "Could not prepare Aurora fonts", failure);
            }
        });
    }

    boolean apply(Player player) {
        var id = player.getUniqueId();
        if (uis.capabilities(id).filter(peer -> peer.schema() >= UiPresentation.APPEARANCE_SCHEMA).isEmpty()) return false;
        var bundle = fonts;
        if (bundle != null && !visuals.resourceReady(id, NAMESPACE, bundle.hash())
                && !visuals.resourceStatus(id).containsKey(NAMESPACE)) {
            visuals.installPreparedResourceBundle(id, NAMESPACE, bundle);
        }
        return true;
    }

    private static Visuals visuals(ExpertBridgeApi api) {
        if (api == null) return null;
        try { return api.visuals(); }
        catch (UnsupportedOperationException unavailable) { return null; }
    }

    private static byte[] fontArchive() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (String face : FONTS) {
                for (String extension : List.of(".json", ".ttf")) {
                    String file = face + extension;
                    var entry = new ZipEntry("assets/" + NAMESPACE + "/font/" + file);
                    entry.setTime(0);
                    zip.putNextEntry(entry);
                    try (var input = AuroraAssets.class.getResourceAsStream("/aurora/font/" + file)) {
                        if (input == null) throw new IOException("Font resource is missing: " + file);
                        input.transferTo(zip);
                    }
                    zip.closeEntry();
                }
            }
            addVariant(zip, "regular", "small", 9);
            addVariant(zip, "regular", "large", 12);
        }
        return bytes.toByteArray();
    }

    private static void addVariant(ZipOutputStream zip, String face, String variant, int size) throws IOException {
        var file = new ZipEntry("assets/" + NAMESPACE + "/font/" + face + "_" + variant + ".json");
        file.setTime(0);
        zip.putNextEntry(file);
        String font = """
                {"providers":[{"type":"ttf","file":"%s:%s.ttf","size":%d,"oversample":2,"shift":[0,0]},
                {"type":"reference","id":"minecraft:default"}]}
                """.formatted(NAMESPACE, face, size);
        zip.write(font.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}

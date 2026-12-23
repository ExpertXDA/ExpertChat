package ru.expertchat.bridge;

import dev.expertbridge.api.ActionId;
import dev.expertbridge.api.GlassMaterial;
import dev.expertbridge.api.UiCanvas;
import dev.expertbridge.api.UiDocument;
import dev.expertbridge.api.UiPresentation;
import dev.expertbridge.api.UiTransition;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class AuroraTheme {
    private static final String BLUE = "#8DC7F1";
    private static final String LILAC = "#C8B6FF";
    private static final String PINK = "#E7A0E9";
    static final int PRIMARY = 0xFF8DC7F1;
    static final int SECONDARY = 0xFFE7A0E9;
    static final int SUCCESS = 0xFF86DCB2;

    private static final UiPresentation.Theme DARK = new UiPresentation.Theme(
            0xFF141B29, 0xFF202738, 0xFF2B3548, 0xFF45516A, 0xFFF0F4FF, 0xFFAAB8CD,
            PRIMARY, SECONDARY, PRIMARY, 0xFFF294A3, SUCCESS);
    private static final UiPresentation.Theme LIGHT = new UiPresentation.Theme(
            0xFFEEF3FB, 0xFFE3EBF7, 0xFFD4DFF1, 0xFF8493AD, 0xFF19253A, 0xFF4F607A,
            0xFF23547B, 0xFF724678, 0xFF23547B, 0xFF932B47, 0xFF236448);

    private static final UiCanvas.Scene DARK_ACCENT = gradient(PRIMARY, SECONDARY);
    private static final UiCanvas.Scene LIGHT_ACCENT = gradient(0xFF497CA7, 0xFF9C5CA4);
    private static final boolean APPEARANCE_AVAILABLE = appearanceAvailable();
    private static final boolean SCALE_AVAILABLE = scaleAvailable();

    private static final class Modern {
        static final UiPresentation.Appearance DARK = appearance(0xFF39465C);
        static final UiPresentation.Appearance LIGHT = appearance(0xFFD4DFF1);
    }

    private AuroraTheme() {}

    static UiPresentation presentation(Player player, Dev38Messenger.Backend backend, boolean modern) {
        boolean light = backend.preference(player, "theme", "dark").equals("light");
        boolean reduced = Boolean.parseBoolean(backend.preference(player, "reducedmotion", "false"));
        String quality = backend.preference(player, "quality", "high");
        boolean glass = !quality.equals("low") && Boolean.parseBoolean(backend.preference(player, "glass", "true"))
                && Boolean.parseBoolean(backend.preference(player, "blur", "true"));
        String stored = backend.preference(player, "accent", BLUE);
        int accent = color(stored, PRIMARY);
        var base = light ? LIGHT : DARK;
        int interactive = light ? 0xFF000000 | ((accent & 0xFCFCFC) >>> 2) : accent;
        int opacity = switch (backend.preference(player, "uiopacity", "91")) {
            case "70" -> 179;
            case "100" -> 255;
            default -> glass ? 232 : 255;
        };
        int shadow = switch (backend.preference(player, "shadowstrength", "45")) {
            case "20" -> 20;
            case "70" -> 70;
            default -> 45;
        };
        int background = (base.background() & 0xFFFFFF) | (opacity << 24);
        var theme = new UiPresentation.Theme(background, base.panel(), base.elevated(), base.border(), base.text(),
                base.muted(), interactive, base.selected(), interactive, base.error(), base.success());
        var material = glass ? new GlassMaterial(background, (accent & 0xFFFFFF) | 0x88000000,
                shadow, true, !reduced, quality.equals("high") ? 2 : 0) : null;
        var transition = reduced ? null : new UiTransition(UiTransition.Effect.FADE, 200);
        var baseStyle = new UiPresentation(theme, reduced, false, 0, reduced ? 0 : 160, material, transition);
        return modern && APPEARANCE_AVAILABLE ? baseStyle.withAppearance(light ? Modern.LIGHT : Modern.DARK) : baseStyle;
    }

    private static UiPresentation.Appearance appearance(int hover) {
        String namespace = Dev38Messenger.NAMESPACE + ":";
        return new UiPresentation.Appearance(namespace + "regular", namespace + "medium", namespace + "bold",
                namespace + "semibold", 9, 5, 7, hover);
    }

    private static boolean appearanceAvailable() {
        try {
            UiPresentation.class.getMethod("appearance");
            return true;
        } catch (NoSuchMethodException unavailable) {
            return false;
        }
    }

    private static boolean scaleAvailable() {
        try {
            UiPresentation.class.getMethod("scalePercent");
            return true;
        } catch (NoSuchMethodException unavailable) {
            return false;
        }
    }

    static UiPresentation scale(UiPresentation style, String value) {
        if (!SCALE_AVAILABLE) return style;
        return switch (value) {
            case "80" -> style.withScale(80);
            case "90" -> style.withScale(90);
            case "110" -> style.withScale(110);
            case "120" -> style.withScale(120);
            default -> style;
        };
    }

    public static UiDocument window(ActionId template, int schema, UiDocument.Node root) {
        if (APPEARANCE_AVAILABLE && root.control() instanceof UiPresentation style && style.appearance() != null) {
            schema = Math.max(schema, UiPresentation.APPEARANCE_SCHEMA);
        }
        if (SCALE_AVAILABLE && root.control() instanceof UiPresentation style && style.scalePercent() != 100) {
            schema = Math.max(schema, UiPresentation.SCALE_SCHEMA);
        }
        return new UiDocument(template, schema, root);
    }

    static UiCanvas.Scene accent(UiPresentation style) {
        return style.theme().text() == LIGHT.text() ? LIGHT_ACCENT : DARK_ACCENT;
    }

    static String accentPreference(String choice) {
        return switch (choice) {
            case "lilac" -> LILAC;
            case "pink" -> PINK;
            default -> BLUE;
        };
    }

    static String accentChoice(String rgb) {
        return switch (rgb.toUpperCase(Locale.ROOT)) {
            case LILAC -> "lilac";
            case PINK, "#FF99C8" -> "pink";
            default -> "blue";
        };
    }

    private static int color(String stored, int fallback) {
        if (!stored.matches("#[0-9a-fA-F]{6}")) return fallback;
        return switch (stored.toUpperCase(Locale.ROOT)) {
            case "#79DFFF" -> PRIMARY;
            case "#FF99C8" -> SECONDARY;
            default -> 0xFF000000 | Integer.parseInt(stored.substring(1), 16);
        };
    }

    private static UiCanvas.Scene gradient(int from, int to) {
        int segments = 16;
        var marks = new ArrayList<UiCanvas.Mark>(segments);
        for (int i = 0; i < segments; i++) {
            double start = (double) i / segments;
            double end = (double) (i + 1) / segments;
            double middle = (start + end) / 2;
            int color = 0xFF000000;
            for (int shift = 0; shift <= 16; shift += 8) {
                int first = (from >> shift) & 255;
                int last = (to >> shift) & 255;
                color |= (int) Math.round(first + (last - first) * middle) << shift;
            }
            marks.add(new UiCanvas.Mark("accent-" + i, UiCanvas.Shape.LINE,
                    List.of(new UiCanvas.Point(start, .5), new UiCanvas.Point(end, .5)),
                    0, .05, color, UiCanvas.Motion.STILL));
        }
        return new UiCanvas.Scene(marks);
    }
}

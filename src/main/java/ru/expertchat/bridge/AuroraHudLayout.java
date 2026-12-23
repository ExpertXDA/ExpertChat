package ru.expertchat.bridge;

import java.util.Optional;

/** Persistent positions are percentages of each widget's available travel. */
public record AuroraHudLayout(Point chat, Point call) {
    public static final String PREFERENCE = "hud-layout";

    public record Point(int x, int y) {
        public Point {
            if (x < 0 || x > 100 || y < 0 || y > 100) throw new IllegalArgumentException("Invalid HUD position");
        }

        static Point anchored(String anchor) {
            return switch (anchor) {
                case "TOP_RIGHT" -> new Point(100, 0);
                case "BOTTOM_RIGHT" -> new Point(100, 100);
                default -> new Point(0, 0);
            };
        }
    }

    static AuroraHudLayout anchored(String chat, String call) {
        return new AuroraHudLayout(Point.anchored(chat), Point.anchored(call));
    }

    public static Optional<AuroraHudLayout> parse(String value) {
        if (!value.matches("[0-9]{1,3},[0-9]{1,3};[0-9]{1,3},[0-9]{1,3}")) return Optional.empty();
        String[] parts = value.split("[,;]");
        try {
            return Optional.of(new AuroraHudLayout(new Point(Integer.parseInt(parts[0]), Integer.parseInt(parts[1])),
                    new Point(Integer.parseInt(parts[2]), Integer.parseInt(parts[3]))));
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    String value() { return chat.x() + "," + chat.y() + ";" + call.x() + "," + call.y(); }
}

package fi.alavesa.firearms;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 0.46/0.47: which animations leave the first-person hands alone.
 * <p>
 * Hand animations that were never fitted to the gun (a reload that moves the hand through the magazine well, an inspect
 * the modeller did not finish) can be switched off per gun, for both hands or for one: for those clips the hand parts keep
 * their holding pose and stay part of the gun model ({@link Mode}). The hands never disappear.
 * <p>
 * Configured with {@code hands.ignore-animations} (+ {@code left-ignore-animations}, {@code right-ignore-animations}) and
 * {@code hands.ignore-mode} in config.yml and, per gun, {@code hands-ignore}, {@code hands-left-ignore},
 * {@code hands-right-ignore}, {@code hands-ignore-mode} under {@code anim:} in guns.yml (a gun's list is ADDED to the global
 * one). A pattern matches the clip's plugin name ("reload", "inspect") or the animation's name in the .bbmodel,
 * case-insensitive, {@code *} = anything.
 */
final class HandAnimationPolicy {
    enum Mode {
        /** hand bones keep their holding pose, every other bone follows the clip: the hand rides whatever carries it (default; 0.46 "gun") */
        STATIC_ATTACHED,
        /** the hand is welded to the receiver bone in its holding-pose grip and moves with it as one rigid piece */
        RECEIVER_LOCKED,
        /** the hand stays exactly at its holding-pose place, whatever moves (0.46 "static") */
        STATIC;

        static Mode parse(String s, Mode fallback) {
            if (s == null) return fallback;
            return switch (s.toLowerCase(Locale.ROOT).trim().replace('-', '_').replace(' ', '_')) {
                case "static_attached", "gun", "model", "follow", "attached" -> STATIC_ATTACHED;
                case "receiver_locked", "receiver", "locked", "welded" -> RECEIVER_LOCKED;
                case "static", "still", "fixed", "rest" -> STATIC;
                default -> fallback;
            };
        }
    }

    /** Which hands a clip is ignored by. */
    static final int LEFT = 1, RIGHT = 2;

    private final List<Pattern> both = new ArrayList<>(), left = new ArrayList<>(), right = new ArrayList<>();
    final Mode mode;

    HandAnimationPolicy(List<String> globs, Mode mode) { this(globs, List.of(), List.of(), mode); }

    HandAnimationPolicy(List<String> globs, List<String> leftGlobs, List<String> rightGlobs, Mode mode) {
        for (String g : globs) if (g != null && !g.isBlank()) both.add(glob(g.toLowerCase(Locale.ROOT).trim()));
        for (String g : leftGlobs) if (g != null && !g.isBlank()) left.add(glob(g.toLowerCase(Locale.ROOT).trim()));
        for (String g : rightGlobs) if (g != null && !g.isBlank()) right.add(glob(g.toLowerCase(Locale.ROOT).trim()));
        this.mode = mode;
    }

    boolean isEmpty() { return both.isEmpty() && left.isEmpty() && right.isEmpty(); }

    /** Does this animation leave BOTH hands alone? {@code key} is the plugin's clip name, {@code bbName} the .bbmodel's. The holding pose never does. */
    boolean ignores(String key, String bbName) { return (sides(key, bbName) & (LEFT | RIGHT)) == (LEFT | RIGHT); }

    /** The hands ({@link #LEFT}, {@link #RIGHT}) that ignore this animation; 0 = none. */
    int sides(String key, String bbName) {
        if (isEmpty() || BBModelAnimations.STATIC.equals(key)) return 0;
        String k = key == null ? "" : key.toLowerCase(Locale.ROOT), b = bbName == null ? "" : bbName.toLowerCase(Locale.ROOT);
        int m = 0;
        if (matches(both, k, b)) m = LEFT | RIGHT;
        if (matches(left, k, b)) m |= LEFT;
        if (matches(right, k, b)) m |= RIGHT;
        return m;
    }

    private static boolean matches(List<Pattern> ps, String k, String b) {
        for (Pattern p : ps) if (p.matcher(k).matches() || p.matcher(b).matches()) return true;
        return false;
    }

    static Pattern glob(String g) {
        StringBuilder sb = new StringBuilder();
        for (char c : g.toCharArray()) sb.append(c == '*' ? ".*" : Pattern.quote(String.valueOf(c)));
        return Pattern.compile(sb.toString());
    }
}

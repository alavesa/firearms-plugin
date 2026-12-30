package fi.alavesa.firearms;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 0.46: which animations leave the first-person hands alone.
 * <p>
 * Hand animations that were never fitted to the gun (a reload that moves the hand through the magazine well, an inspect
 * the modeller did not finish) can be switched off per gun: for those clips the hand parts keep their holding pose
 * ({@link Mode#GUN}: they still ride every bone that moves the GUN, so they stay attached to the model; {@link Mode#STATIC}:
 * they stay exactly where the holding pose puts them, whatever moves). The hands never disappear.
 * <p>
 * Configured with {@code hands.ignore-animations} / {@code hands.ignore-mode} in config.yml and, per gun, the same two keys
 * as {@code hands-ignore} / {@code hands-ignore-mode} under {@code anim:} in guns.yml. A pattern matches the clip's
 * plugin name ("reload", "inspect") or the animation's name in the .bbmodel, case-insensitive, {@code *} = anything.
 */
final class HandAnimationPolicy {
    enum Mode {
        /** the hand follows every bone except hand bones (and what hangs under them): attached to the gun model */
        GUN,
        /** the hand stays at its holding-pose place in the gun model, whatever the clip moves */
        STATIC;

        static Mode parse(String s, Mode fallback) {
            if (s == null) return fallback;
            return switch (s.toLowerCase(Locale.ROOT).trim()) {
                case "gun", "model", "follow", "attached" -> GUN;
                case "static", "still", "fixed", "rest" -> STATIC;
                default -> fallback;
            };
        }
    }

    private final List<Pattern> patterns = new ArrayList<>();
    final Mode mode;

    HandAnimationPolicy(List<String> globs, Mode mode) {
        for (String g : globs) if (g != null && !g.isBlank()) patterns.add(glob(g.toLowerCase(Locale.ROOT).trim()));
        this.mode = mode;
    }

    boolean isEmpty() { return patterns.isEmpty(); }

    /** Does this animation leave the hands alone? {@code key} is the plugin's clip name, {@code bbName} the .bbmodel's. The holding pose never does. */
    boolean ignores(String key, String bbName) {
        if (patterns.isEmpty() || BBModelAnimations.STATIC.equals(key)) return false;
        String k = key == null ? "" : key.toLowerCase(Locale.ROOT), b = bbName == null ? "" : bbName.toLowerCase(Locale.ROOT);
        for (Pattern p : patterns) if (p.matcher(k).matches() || p.matcher(b).matches()) return true;
        return false;
    }

    static Pattern glob(String g) {
        StringBuilder sb = new StringBuilder();
        for (char c : g.toCharArray()) sb.append(c == '*' ? ".*" : Pattern.quote(String.valueOf(c)));
        return Pattern.compile(sb.toString());
    }
}

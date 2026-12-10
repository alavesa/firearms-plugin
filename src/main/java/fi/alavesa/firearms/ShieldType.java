package fi.alavesa.firearms;

import org.bukkit.configuration.ConfigurationSection;

/**
 * One shield (shields.yml). Since 0.41 a shield is a RIG MODEL like a gun: its .bbmodel is converted by /firearms pack in
 * display mode (parts, clips, poses.bin), drawn by {@link DisplayRig} in the off hand next to a gun or in the main hand on
 * its own, swayed by the animator like a gun (walk / run / crouch), with its own equip animations ({@code equip} alone,
 * {@code equip_gun} next to a gun) stretched to {@code equipSeconds}, and the walk / run / idle loops of its model.
 * <ul>
 * <li>{@code lowered-hand} / {@code raised-hand}: where the shield's hand point sits in view space (blocks: right, up,
 *     back) when lowered (the hip pose, like a gun's) and when raised (like a gun's sights). Off-hand defaults are the
 *     mirror of the gun hand; a shield alone in the main hand uses the right-hand values.</li>
 * <li>{@code raised-pose}: offset (sixteenths), rotation (degrees), scale applied about the hand point when raised - the
 *     shield's equivalent of a gun's aim-pose, edited live with {@code /firearms shieldpose <shield> raised ...}.</li>
 * <li>{@code lowered-pose} / {@code lean-pose}: extra offset + rotation while lowered / while leaning (the shield moves the
 *     other way from the gun when the player leans out).</li>
 * <li>{@code gun.raised} / {@code gun.lean}: where the GUN goes behind the raised shield and when leaning out.</li>
 * </ul>
 */
public record ShieldType(
    String id,
    String name,
    String model,              // the .bbmodel: models/shields/<x>.bbmodel = "shields/<x>" (generated as a placeholder when missing)
    int durability,            // hits before it breaks (a bullet costs its round's `ap`, default 1; a melee hit 1)
    double coverageDegrees,    // half-angle of the protected cone in front of the holder, next to a gun
    double coverageAloneDegrees, // ... held on its own (both hands on it: wider)
    boolean blockMelee,
    boolean blockProjectiles,
    double damageThrough,      // share of a blocked bullet's damage that still reaches the holder next to a gun (alone: 0)
    double weight,             // kg while raised: walk-speed penalty like a gun's weight
    double equipSeconds,       // the equip clip is stretched to this; the shield cannot be raised before it is over
    ConfigurationSection section   // the whole shields.yml entry (poses, hands, sway, display, anim-names ...)
) {
    static final double[] DEF_LOWERED_OFF = {0, 0, 0}, DEF_LOWERED_ROT = {0, 0, 0};
    static final double[] DEF_RAISED_OFF = {0, 0, 0}, DEF_RAISED_ROT = {0, 0, 0};
    static final double[] DEF_LEAN_OFF = {-3, 0, 0}, DEF_LEAN_ROT = {0, 12, 0};
    static final double[] DEF_GUN_RAISED_OFF = {1, -4.5, 3}, DEF_GUN_RAISED_ROT = {-28, 22, 0};
    static final double[] DEF_GUN_LEAN_OFF = {4, 1, 0}, DEF_GUN_LEAN_ROT = {0, -6, 0};
    /** The off hand's rest point (the mirror of display.rig.hand) and where a raised shield's hand point goes (centred, near). */
    static final double[] DEF_LOWERED_HAND_OFF = {-0.56, -0.52, -0.72}, DEF_RAISED_HAND_OFF = {-0.14, -0.30, -0.85};
    static final double[] DEF_LOWERED_HAND_MAIN = {0.56, -0.52, -0.72}, DEF_RAISED_HAND_MAIN = {0.10, -0.30, -0.85};

    /** {offset x,y,z (sixteenths), rotation x,y,z (degrees), scale} of a shield pose: lowered / raised / lean. */
    double[] pose(String state) {
        double[] off, rot;
        switch (state) {
            case "raised" -> { off = DEF_RAISED_OFF; rot = DEF_RAISED_ROT; }
            case "lean" -> { off = DEF_LEAN_OFF; rot = DEF_LEAN_ROT; }
            default -> { off = DEF_LOWERED_OFF; rot = DEF_LOWERED_ROT; }
        }
        double scale = 1.0;
        if (section != null) {
            ConfigurationSection s = section.getConfigurationSection(state + "-pose");
            if (s == null) s = section.getConfigurationSection("pose." + state);   // the 0.38 layout
            if (s != null) { off = vec3(s, "offset", off); rot = vec3(s, "rotation", rot); scale = s.getDouble("scale", 1.0); }
        }
        return new double[]{off[0], off[1], off[2], rot[0], rot[1], rot[2], scale};
    }

    /** {offset x,y,z (sixteenths), rotation x,y,z (degrees)} of the gun's stance: raised / lean. */
    double[] gunPose(String state) {
        double[] off = state.equals("lean") ? DEF_GUN_LEAN_OFF : DEF_GUN_RAISED_OFF, rot = state.equals("lean") ? DEF_GUN_LEAN_ROT : DEF_GUN_RAISED_ROT;
        if (section != null) {
            ConfigurationSection s = section.getConfigurationSection("gun." + state);
            if (s != null) { off = vec3(s, "offset", off); rot = vec3(s, "rotation", rot); }
        }
        return new double[]{off[0], off[1], off[2], rot[0], rot[1], rot[2]};
    }

    /** The hand point (view space, blocks) for the lowered / raised state, in the off hand or the main hand. */
    double[] hand(boolean raised, boolean offHand) {
        double[] def = raised ? (offHand ? DEF_RAISED_HAND_OFF : DEF_RAISED_HAND_MAIN) : (offHand ? DEF_LOWERED_HAND_OFF : DEF_LOWERED_HAND_MAIN);
        if (section == null) return def.clone();
        double[] v = vec3(section, (raised ? "raised-hand" : "lowered-hand") + (offHand ? "" : "-main"), null);
        if (v == null && !offHand) { v = vec3(section, raised ? "raised-hand" : "lowered-hand", null); if (v != null) v = new double[]{-v[0], v[1], v[2]}; }   // the main-hand point = the off-hand one mirrored
        return v == null ? def.clone() : v;
    }
    /** The aim-pose equivalent for the rig's hand chain (raised-pose). */
    ConfigurationSection raisedPose() {
        if (section == null) return null;
        ConfigurationSection s = section.getConfigurationSection("raised-pose");
        return s != null ? s : section.getConfigurationSection("pose.raised");
    }

    static double[] vec3(ConfigurationSection c, String key, double[] def) {
        java.util.List<Double> l = c.getDoubleList(key);
        return l.size() == 3 ? new double[]{l.get(0), l.get(1), l.get(2)} : def;
    }
}

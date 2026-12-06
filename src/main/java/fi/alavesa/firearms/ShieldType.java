package fi.alavesa.firearms;

import org.bukkit.configuration.ConfigurationSection;

/**
 * One shield (shields.yml). A shield is held in the OFF hand next to a gun (or alone in the main hand); right-click raises
 * and lowers it, Q leans the gun out past its edge. Poses are view-space placements of the shield model in front of the
 * camera ({@code offset} in sixteenths of a block: right, up, forward; {@code rotation} XYZ degrees; {@code scale}), and
 * {@code gun.raised} / {@code gun.lean} are the gun's stance offsets about the hand point in the same units.
 */
public record ShieldType(
    String id,
    String name,
    String model,              // custom_model_data string: models/shields/<x>.bbmodel = "shields/<x>", or a top-level models/<x>.bbmodel
    int durability,            // hits before it breaks (a bullet costs its round's `ap`, default 1; a melee hit 1)
    double coverageDegrees,    // half-angle of the protected cone in front of the holder (a hit from further round goes past)
    boolean blockMelee,
    boolean blockProjectiles,
    double damageThrough,      // share of a blocked bullet's damage that still reaches the holder (0 = none)
    double weight,             // kg while raised: walk-speed penalty like a gun's weight
    ConfigurationSection poses // pose.lowered / pose.raised / pose.lean (shield) and gun.raised / gun.lean (gun stance)
) {
    static final double[] DEF_LOWERED_OFF = {-7, -9, -8}, DEF_LOWERED_ROT = {0, 25, 10};
    static final double[] DEF_RAISED_OFF = {-2.5, -2, -7}, DEF_RAISED_ROT = {0, 0, 0};
    static final double[] DEF_LEAN_OFF = {-6, -2, -7}, DEF_LEAN_ROT = {0, 15, 0};
    static final double[] DEF_GUN_RAISED_OFF = {1, -4.5, 3}, DEF_GUN_RAISED_ROT = {-28, 22, 0};
    static final double[] DEF_GUN_LEAN_OFF = {4, 1, 0}, DEF_GUN_LEAN_ROT = {0, -6, 0};

    /** {offset x,y,z (sixteenths), rotation x,y,z (degrees), scale} of a shield pose: lowered / raised / lean. */
    double[] pose(String state) {
        double[] off, rot;
        switch (state) {
            case "raised" -> { off = DEF_RAISED_OFF; rot = DEF_RAISED_ROT; }
            case "lean" -> { off = DEF_LEAN_OFF; rot = DEF_LEAN_ROT; }
            default -> { off = DEF_LOWERED_OFF; rot = DEF_LOWERED_ROT; }
        }
        double scale = 1.0;
        if (poses != null) {
            ConfigurationSection s = poses.getConfigurationSection("pose." + state);
            if (s != null) { off = vec3(s, "offset", off); rot = vec3(s, "rotation", rot); scale = s.getDouble("scale", 1.0); }
        }
        return new double[]{off[0], off[1], off[2], rot[0], rot[1], rot[2], scale};
    }

    /** {offset x,y,z (sixteenths), rotation x,y,z (degrees)} of the gun's stance: raised / lean. */
    double[] gunPose(String state) {
        double[] off = state.equals("lean") ? DEF_GUN_LEAN_OFF : DEF_GUN_RAISED_OFF, rot = state.equals("lean") ? DEF_GUN_LEAN_ROT : DEF_GUN_RAISED_ROT;
        if (poses != null) {
            ConfigurationSection s = poses.getConfigurationSection("gun." + state);
            if (s != null) { off = vec3(s, "offset", off); rot = vec3(s, "rotation", rot); }
        }
        return new double[]{off[0], off[1], off[2], rot[0], rot[1], rot[2]};
    }

    static double[] vec3(ConfigurationSection c, String key, double[] def) {
        java.util.List<Double> l = c.getDoubleList(key);
        return l.size() == 3 ? new double[]{l.get(0), l.get(1), l.get(2)} : def;
    }
}

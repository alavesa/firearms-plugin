package fi.alavesa.firearms;

/** A loose round type (mags.yml ammo:): fills magazines, or loads pump-action guns directly. {@code ap} (0.38) is the
 *  round's armour-penetration rating: a vest / helmet of a lower ballistic class stops it, and every blocked (or
 *  penetrating) hit costs the armour and a shield that many durability points. */
public record AmmoType(String id, String name, String model, int stack, double ap) {
    public AmmoType(String id, String name, String model, int stack) { this(id, name, model, stack, 1.0); }
}

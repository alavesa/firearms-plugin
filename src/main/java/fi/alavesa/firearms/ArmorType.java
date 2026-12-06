package fi.alavesa.firearms;

/**
 * A ballistic vest (config.yml armor:), worn in the chest slot. 0.38 (SCP:CB style): it gives NO extra health. It covers
 * the torso only - a bullet into the body zone is stopped when the round's armour-penetration rating ({@code ap}, mags.yml)
 * is at most the vest's {@code ballisticClass}; a stopped bullet costs the vest {@code ap} points of its {@code shots}
 * durability (the item's own durability bar) and does the wearer {@code 1 - mitigation} of its damage (0 with the default
 * mitigation 1). A round above the vest's class goes through with {@code penetratedMitigation} taken off and still costs
 * durability. Arms, legs and the head are never covered. At 0 the vest is destroyed and removed.
 */
public record ArmorType(String id, String name, String model, int shots, double ballisticClass, double mitigation, double penetratedMitigation, int color) { }

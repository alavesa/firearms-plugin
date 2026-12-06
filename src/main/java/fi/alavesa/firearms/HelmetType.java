package fi.alavesa.firearms;

/**
 * A helmet (config.yml helmets:, 0.38): a custom .bbmodel worn in the head slot (the client draws a head-slot item that has
 * no armour texture as its item model, HEAD display context - the model's Display > Head transform in Blockbench places it).
 * <ul>
 * <li>{@code bulletproof}: a bullet into the head zone is stopped when its {@code ap} is at most {@code ballisticClass}:
 *     the wearer takes {@code 1 - mitigation} of the damage, the helmet loses {@code ap} of its {@code shots}. A stronger
 *     round goes through (with {@code penetratedMitigation} off) and still costs durability.</li>
 * <li>not bulletproof (a hard hat, a cap, a hazmat hood): bullets go straight through at full damage and cost the helmet
 *     one point; melee, fall, contact and wall-impact damage is reduced by {@code protection} while it is worn.</li>
 * </ul>
 * At 0 durability the helmet breaks and is removed.
 */
public record HelmetType(String id, String name, String model, boolean bulletproof, double ballisticClass, int shots, double mitigation, double penetratedMitigation, double protection) { }

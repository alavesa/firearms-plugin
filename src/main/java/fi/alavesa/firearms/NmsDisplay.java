package fi.alavesa.firearms;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Client-side item_display entities, by packets only: nothing is added to the world, nobody else sees them.
 * Everything goes through reflection on the server's own (unobfuscated, 26.x) classes, so the plugin still
 * compiles against the API jar. {@link #available()} says whether the server's classes matched.
 */
final class NmsDisplay {
    private static boolean ok;
    private static String problem = "not initialised";
    private static Constructor<?> itemDisplayCtor, addEntityCtor, setDataCtor, passengersCtor, removeCtor, transformationCtor, matrixCtor;
    private static Constructor<?> transformationPartsCtor;   // 0.40: (translation, left rotation, scale, right rotation)
    private static Method getUuid, getX, getY, getZ, getType;
    private static Object vec3Zero;
    private static Object itemDisplayType, interactionType, billboardCenter, contextFixed;
    private static Constructor<?> interactionCtor;
    private static Method setInteractionWidth, setInteractionHeight;
    private static Method setTransformation, setInterpDuration, setInterpDelay, setBillboard, setViewRange, setItemStack, setItemTransform,
        getId, getEntityData, nonDefaultValues, packDirty, setPos, asNms, worldHandle, matrixSet;
    private static Method setBrightnessOverride; private static Constructor<?> brightnessCtor;   // optional (the muzzle flash)

    static {
        try {
            Class<?> entity = Class.forName("net.minecraft.world.entity.Entity");
            Class<?> display = Class.forName("net.minecraft.world.entity.Display");
            Class<?> itemDisplay = Class.forName("net.minecraft.world.entity.Display$ItemDisplay");
            Class<?> entityType = Class.forName("net.minecraft.world.entity.EntityType");
            Class<?> level = Class.forName("net.minecraft.world.level.Level");
            Class<?> nmsStack = Class.forName("net.minecraft.world.item.ItemStack");
            Class<?> transformation = Class.forName("com.mojang.math.Transformation");
            Class<?> matrix4f = Class.forName("org.joml.Matrix4f");
            Class<?> matrix4fc = Class.forName("org.joml.Matrix4fc");
            Class<?> billboard = Class.forName("net.minecraft.world.entity.Display$BillboardConstraints");
            Class<?> context = Class.forName("net.minecraft.world.item.ItemDisplayContext");
            Class<?> synched = Class.forName("net.minecraft.network.syncher.SynchedEntityData");
            itemDisplayType = null;
            // 26.3 moved the vanilla constants to EntityTypes; older servers keep them on EntityType; the registry is the fallback
            for (String holder : new String[]{"net.minecraft.world.entity.EntityTypes", "net.minecraft.world.entity.EntityType"}) {
                if (itemDisplayType != null) break;
                try { for (Field f : Class.forName(holder).getFields()) if (f.getName().equals("ITEM_DISPLAY")) { itemDisplayType = f.get(null); break; } } catch (ClassNotFoundException ignored) { }
            }
            if (itemDisplayType == null) {
                Object reg = Class.forName("net.minecraft.core.registries.BuiltInRegistries").getField("ENTITY_TYPE").get(null);
                Class<?> ident = Class.forName("net.minecraft.resources.Identifier");
                Object key = ident.getMethod("parse", String.class).invoke(null, "minecraft:item_display");
                for (Method m : reg.getClass().getMethods()) {
                    if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == ident && (m.getName().equals("getValue") || m.getName().equals("get"))) {
                        Object v = m.invoke(reg, key);
                        if (v instanceof java.util.Optional<?> o) v = o.orElse(null);
                        if (v != null && entityType.isInstance(v)) { itemDisplayType = v; break; }
                    }
                }
            }
            if (itemDisplayType == null) throw new IllegalStateException("EntityType ITEM_DISPLAY not found (EntityTypes / EntityType / registry)");
            itemDisplayCtor = itemDisplay.getConstructor(entityType, level);
            // the spacer between player and rig (see Spacer)
            for (String holder : new String[]{"net.minecraft.world.entity.EntityTypes", "net.minecraft.world.entity.EntityType"}) {
                if (interactionType != null) break;
                try { for (Field f : Class.forName(holder).getFields()) if (f.getName().equals("INTERACTION")) { interactionType = f.get(null); break; } } catch (ClassNotFoundException ignored) { }
            }
            if (interactionType == null) throw new IllegalStateException("EntityType INTERACTION not found");
            Class<?> interaction = Class.forName("net.minecraft.world.entity.Interaction");
            interactionCtor = interaction.getConstructor(entityType, level);
            setInteractionWidth = interaction.getMethod("setWidth", float.class);
            setInteractionHeight = interaction.getMethod("setHeight", float.class);
            billboardCenter = billboard.getField("CENTER").get(null);
            contextFixed = context.getField("FIXED").get(null);
            setTransformation = display.getMethod("setTransformation", transformation);
            setInterpDuration = display.getMethod("setTransformationInterpolationDuration", int.class);
            setInterpDelay = display.getMethod("setTransformationInterpolationDelay", int.class);
            setBillboard = display.getMethod("setBillboardConstraints", billboard);
            setViewRange = display.getMethod("setViewRange", float.class);
            setItemStack = itemDisplay.getMethod("setItemStack", nmsStack);
            setItemTransform = itemDisplay.getMethod("setItemTransform", context);
            getId = entity.getMethod("getId");
            getEntityData = entity.getMethod("getEntityData");
            setPos = entity.getMethod("setPos", double.class, double.class, double.class);
            nonDefaultValues = synched.getMethod("getNonDefaultValues");
            packDirty = synched.getMethod("packDirty");
            transformationCtor = transformation.getConstructor(matrix4fc);
            try { transformationPartsCtor = transformation.getConstructor(Class.forName("org.joml.Vector3fc"), Class.forName("org.joml.Quaternionfc"), Class.forName("org.joml.Vector3fc"), Class.forName("org.joml.Quaternionfc")); }
            catch (Throwable t) { transformationPartsCtor = null; }
            matrixCtor = matrix4f.getConstructor();
            matrixSet = matrix4f.getMethod("set", float.class, float.class, float.class, float.class, float.class, float.class, float.class, float.class, float.class, float.class, float.class, float.class, float.class, float.class, float.class, float.class);
            // the explicit constructor: the (Entity, int, BlockPos) one takes the POSITION from the BlockPos (it is for paintings),
            // which put every rig part at 0,0,0 in 0.25-0.29 - the reason no rig was ever seen
            Class<?> vec3 = Class.forName("net.minecraft.world.phys.Vec3");
            vec3Zero = vec3.getField("ZERO").get(null);
            addEntityCtor = Class.forName("net.minecraft.network.protocol.game.ClientboundAddEntityPacket").getConstructor(int.class, java.util.UUID.class, double.class, double.class, double.class, float.class, float.class, entityType, int.class, vec3, double.class);
            getUuid = entity.getMethod("getUUID"); getX = entity.getMethod("getX"); getY = entity.getMethod("getY"); getZ = entity.getMethod("getZ"); getType = entity.getMethod("getType");
            setDataCtor = Class.forName("net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket").getConstructor(int.class, List.class);
            passengersCtor = Class.forName("net.minecraft.network.protocol.game.ClientboundSetPassengersPacket").getConstructor(entity);
            removeCtor = Class.forName("net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket").getConstructor(int[].class);
            asNms = Class.forName("org.bukkit.craftbukkit.inventory.CraftItemStack").getMethod("asNMSCopy", ItemStack.class);
            try {
                Class<?> brightness = Class.forName("net.minecraft.util.Brightness");
                brightnessCtor = brightness.getConstructor(int.class, int.class);
                setBrightnessOverride = display.getMethod("setBrightnessOverride", brightness);
            } catch (Throwable t) { setBrightnessOverride = null; brightnessCtor = null; }
            ok = true; problem = "";
        } catch (Throwable t) {
            ok = false; problem = t.toString();
        }
    }

    static boolean available() { return ok; }
    static String problem() { return problem; }

    /** One client-side item_display: the server-side entity object exists only to build packets. */
    static final class Part {
        final Object entity; final int id;
        Part(Object entity, int id) { this.entity = entity; this.id = id; }
    }

    /**
     * The spacer: a client-side interaction entity of width 0 and NEGATIVE height that rides the player, with the rig
     * riding it. A passenger sits at its vehicle's passenger point, which for an interaction is (0, height, 0): with
     * height = eye height - passenger point of the player (-0.18 standing, -0.23 sneaking), the rig's origin is
     * exactly the camera. Then the billboarded rig turns about the eye itself and needs no pitch correction from the
     * server at all - that correction, always a network round trip late, was the gun's sway when looking up and
     * down, and its sneak counterpart the dip when crouching. The client never aims clicks at it: it rides the
     * player, and the client skips everything that shares a vehicle with the camera entity.
     */
    static Part createSpacer(Player viewer, float height) throws Exception {
        Object world = viewer.getWorld();
        if (worldHandle == null) worldHandle = world.getClass().getMethod("getHandle");
        Object e = interactionCtor.newInstance(interactionType, worldHandle.invoke(world));
        setInteractionWidth.invoke(e, 0f);
        setInteractionHeight.invoke(e, height);
        var loc = viewer.getLocation();
        setPos.invoke(e, loc.getX(), loc.getY() + viewer.getHeight(), loc.getZ());
        return new Part(e, (Integer) getId.invoke(e));
    }

    /** New spacer height (sent with {@link #update}). */
    static void spacerHeight(Part p, float height) throws Exception { setInteractionHeight.invoke(p.entity, height); }

    /** Make an item_display showing `stack` (fixed context, billboard CENTER = camera-aligned), not in the world. */
    static Part create(Player viewer, ItemStack stack, float viewRange) throws Exception {
        Object world = viewer.getWorld();
        if (worldHandle == null) worldHandle = world.getClass().getMethod("getHandle");
        Object level = worldHandle.invoke(world);
        Object e = itemDisplayCtor.newInstance(itemDisplayType, level);
        setItemStack.invoke(e, asNms.invoke(null, stack));
        setItemTransform.invoke(e, contextFixed);
        setBillboard.invoke(e, billboardCenter);
        setViewRange.invoke(e, viewRange);
        var loc = viewer.getLocation();
        setPos.invoke(e, loc.getX(), loc.getY(), loc.getZ());
        return new Part(e, (Integer) getId.invoke(e));
    }

    /** Set the entity's transformation (a 4x4, row-major) and how many ticks the client blends into it. 0.40: the matrix is
     *  split into translation / rotation / scale by {@link TransformComponents} (consistent from tick to tick) instead of the
     *  server's SVD, whose left/right rotation split jumped between frames and made parts spin while interpolating. */
    static void transform(Part p, double[][] m, int durationTicks) throws Exception {
        TransformComponents.Parts c = transformationPartsCtor == null ? null : TransformComponents.of(m);
        if (c != null && !c.sheared()) {
            setTransformation.invoke(p.entity, transformationPartsCtor.newInstance(c.translation(), c.rotation(), c.scale(), new org.joml.Quaternionf()));
            setInterpDuration.invoke(p.entity, durationTicks);
            setInterpDelay.invoke(p.entity, 0);
            return;
        }
        Object mat = matrixCtor.newInstance();
        // joml set(...) takes column-major arguments m00 m01 m02 m03 (first COLUMN) ...
        matrixSet.invoke(mat,
            (float) m[0][0], (float) m[1][0], (float) m[2][0], (float) m[3][0],
            (float) m[0][1], (float) m[1][1], (float) m[2][1], (float) m[3][1],
            (float) m[0][2], (float) m[1][2], (float) m[2][2], (float) m[3][2],
            (float) m[0][3], (float) m[1][3], (float) m[2][3], (float) m[3][3]);
        setTransformation.invoke(p.entity, transformationCtor.newInstance(mat));
        setInterpDuration.invoke(p.entity, durationTicks);
        setInterpDelay.invoke(p.entity, 0);
    }

    static void item(Part p, ItemStack stack) throws Exception { setItemStack.invoke(p.entity, asNms.invoke(null, stack)); }
    /** A fixed brightness for this part (block light, sky light 0..15): the muzzle flash is drawn full bright whatever the
     *  room's light. False when this server's classes have no brightness override. */
    static boolean brightness(Part p, int block, int sky) {
        if (setBrightnessOverride == null || brightnessCtor == null) return false;
        try { setBrightnessOverride.invoke(p.entity, brightnessCtor.newInstance(Math.max(0, Math.min(15, block)), Math.max(0, Math.min(15, sky)))); return true; }
        catch (Exception e) { return false; }
    }
    /** Back to the light of the block the part is in (the lens of a flashlight that was switched off). */
    static boolean brightnessOff(Part p) {
        if (setBrightnessOverride == null) return false;
        try { setBrightnessOverride.invoke(p.entity, new Object[]{null}); return true; } catch (Exception e) { return false; }
    }
    static void moveTo(Part p, double x, double y, double z) throws Exception { setPos.invoke(p.entity, x, y, z); }

    /** The spawn packet and the full metadata of a part, for a bundle (the same packets {@link #spawn} sends). */
    static List<Object> spawnPackets(Part p) throws Exception {
        List<Object> out = new ArrayList<>();
        out.add(addEntityCtor.newInstance(p.id, getUuid.invoke(p.entity), getX.invoke(p.entity), getY.invoke(p.entity), getZ.invoke(p.entity), 0f, 0f, getType.invoke(p.entity), 0, vec3Zero, 0.0));
        Object data = getEntityData.invoke(p.entity);
        List<?> values = (List<?>) nonDefaultValues.invoke(data);
        if (values != null && !values.isEmpty()) out.add(setDataCtor.newInstance(p.id, values));
        packDirty.invoke(data);
        return out;
    }
    /** The riding packet: the viewer as the vehicle of `parts`. */
    static Object ridePacket(Player viewer, List<Part> parts) throws Exception { return PassengersPacket.make(NmsRecoil.getHandle(viewer), parts); }
    /** The riding packet: a client-side part (the spacer) as the vehicle of `parts`. */
    static Object ridePacket(Part vehicle, List<Part> parts) throws Exception { return PassengersPacket.make(vehicle.entity, parts); }

    /** Spawn packet + full metadata for a fresh part. */
    static void spawn(Player viewer, Part p) throws Exception {
        Object conn = NmsRecoil.connection(NmsRecoil.getHandle(viewer));
        NmsRecoil.send(conn, addEntityCtor.newInstance(p.id, getUuid.invoke(p.entity), getX.invoke(p.entity), getY.invoke(p.entity), getZ.invoke(p.entity), 0f, 0f, getType.invoke(p.entity), 0, vec3Zero, 0.0));
        Object data = getEntityData.invoke(p.entity);
        List<?> values = (List<?>) nonDefaultValues.invoke(data);
        if (values != null && !values.isEmpty()) NmsRecoil.send(conn, setDataCtor.newInstance(p.id, values));
        packDirty.invoke(data);   // clear the dirty flags we just sent
    }

    /** Send only what changed since the last send. */
    static void update(Player viewer, Part p) throws Exception {
        Object pk = updatePacket(p);
        if (pk != null) NmsRecoil.send(NmsRecoil.connection(NmsRecoil.getHandle(viewer)), pk);
    }

    /** The metadata packet for what changed since the last send, or null if nothing did. */
    static Object updatePacket(Part p) throws Exception {
        Object data = getEntityData.invoke(p.entity);
        List<?> values = (List<?>) packDirty.invoke(data);
        if (values == null || values.isEmpty()) return null;
        return setDataCtor.newInstance(p.id, values);
    }

    private static Constructor<?> bundleCtor;
    private static boolean bundleTried;

    /** Send packets as ONE ClientboundBundlePacket, so the client handles them together (one at a time if the server has none). */
    static void sendAll(Player viewer, List<Object> packets) throws Exception {
        if (packets.isEmpty()) return;
        Object conn = NmsRecoil.connection(NmsRecoil.getHandle(viewer));
        if (!bundleTried) {
            bundleTried = true;
            try { bundleCtor = Class.forName("net.minecraft.network.protocol.game.ClientboundBundlePacket").getConstructor(Iterable.class); }
            catch (Throwable ignored) { }
        }
        if (packets.size() > 1 && bundleCtor != null) { NmsRecoil.send(conn, bundleCtor.newInstance(packets)); return; }
        for (Object pk : packets) NmsRecoil.send(conn, pk);
    }
    static boolean bundles() { return bundleCtor != null; }

    /** Make the parts ride the viewer (client-side), so they follow the camera position every frame. */
    static void ride(Player viewer, List<Part> parts) throws Exception {
        rideOn(viewer, NmsRecoil.getHandle(viewer), parts);
    }

    /** Make the parts ride another client-side part (the spacer). */
    static void ride(Player viewer, Part vehicle, List<Part> parts) throws Exception {
        Object conn = NmsRecoil.connection(NmsRecoil.getHandle(viewer));
        NmsRecoil.send(conn, PassengersPacket.make(vehicle.entity, parts));
    }

    private static void rideOn(Player viewer, Object handle, List<Part> parts) throws Exception {
        // The passengers packet reads the vehicle's passenger list; we cannot touch the real list, so write the packet by hand:
        // entity id of the vehicle + the ids. The packet class only has the (Entity) constructor, so build it through its
        // StreamCodec-free path: a FriendlyByteBuf-free constructor does not exist in 26.x, hence the small detour below.
        Object conn = NmsRecoil.connection(handle);
        NmsRecoil.send(conn, PassengersPacket.make(handle, parts));
    }

    static void remove(Player viewer, List<Part> parts) throws Exception {
        if (parts.isEmpty()) return;
        int[] ids = new int[parts.size()];
        for (int i = 0; i < ids.length; i++) ids[i] = parts.get(i).id;
        NmsRecoil.send(NmsRecoil.connection(NmsRecoil.getHandle(viewer)), removeCtor.newInstance((Object) ids));
    }

    /** ClientboundSetPassengersPacket has only an (Entity) constructor that copies the entity's real passenger list.
     *  The packet's fields are (int vehicle, int[] passengers): they are set by reflection after constructing it from
     *  the viewer (whose real list is normally empty). */
    static final class PassengersPacket {
        private static Field vehicleField, passengersField;
        static Object make(Object vehicle, List<Part> parts) throws Exception {
            Object pkt = passengersCtor.newInstance(vehicle);
            if (passengersField == null) {
                for (Field f : pkt.getClass().getDeclaredFields()) {
                    if (f.getType() == int[].class) passengersField = f;
                    else if (f.getType() == int.class) vehicleField = f;
                }
                if (passengersField == null) throw new IllegalStateException("passengers field not found");
                passengersField.setAccessible(true);
                if (vehicleField != null) vehicleField.setAccessible(true);
            }
            int[] ids = new int[parts.size()];
            for (int i = 0; i < ids.length; i++) ids[i] = parts.get(i).id;
            passengersField.set(pkt, ids);
            return pkt;
        }
    }

    static List<Integer> ids(List<Part> parts) { List<Integer> out = new ArrayList<>(); for (Part p : parts) out.add(p.id); return out; }
}

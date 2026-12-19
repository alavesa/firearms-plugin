# Firearms plugin

Ray-based guns for Paper 26.x: hold-to-spray, F reload, hold right-click to aim, magazines, hitscan plus slowing
projectiles, wall penetration, packet recoil, craters, blood, vests, grenades, and a resource-pack generator that
turns Blockbench models and animations into first-person gun models delivered through RP Engine.

## Install

1. Paper 26.2 or newer. RP Engine is optional but recommended (pack delivery, flinch emotes).
2. Drop `Firearms-<version>.jar` into `plugins/` - delete any older Firearms jar first, Paper loads only the first
   jar of a name.
3. Start once; `plugins/Firearms/` gets `config.yml`, `guns.yml`, `mags.yml`, `grenades.yml` and `models/`.
4. Put `.bbmodel` files into `models/` (one per gun, named like the gun's `model:` in guns.yml), run
   `/firearms pack`. With RP Engine installed the pack is merged into RP Engine's pack and sent to everyone; see
   [RPENGINE.md](RPENGINE.md). Without it, `pack.host.mode` chooses between an upload host, a built-in HTTP server
   or a URL of your own.

Pack delivery (0.23): `pack.host.mode: auto` serves `Firearms-pack.zip` on the Minecraft port itself, so there is
no port to open and nothing to upload; the client downloads it as a second pack next to the server's own (RP Engine's,
if installed). Behind a Velocity/Bungee proxy, which forwards only the game protocol, set `upload`. The `rpengine`
mode still exists but is not for animated packs: RP Engine reads every file of its content folder on the main
thread at every reload and start, which with 100 000 frame files freezes the server for a minute.

## Controls

| Input | Does |
| --- | --- |
| Left-click | fire (semi: one shot per click; auto: hold to spray); with a flashlight: light on / off |
| Hold right-click | aim down the sight: zoom, tighter spread, the gun's aim pose |
| Right-click with a shield in the off hand | raise / lower the shield (0.38); the sight does not come up |
| Hold Q with the shield raised | lean the gun out past the shield's edge and fire; a tap of Q toggles the lean (0.38) |
| F | reload (magazine swap, or one round for pump guns); F again with a full gun = inspect; ends a lean first |
| Sneak | tighter spread, like aiming |
| Right-click with a magazine | fill it from loose rounds |
| `/firearms attachments` | the attachment menu for the gun in hand (0.38) |
| Left-click with a grenade | unpin and throw |
- `/firearms mode`: switch a `semi,auto` gun between auto and semi (right-click aims since 0.19).


## Viewmodel (0.27)

`/viewmodel <right> <up> <forward>` moves every gun on your own screen; each value is -5..5, one unit = one sixteenth
of a block (a model pixel). `/viewmodel reset` and `/viewmodel show`. It is one offset for all guns: where each gun
sits relative to the others is the model's business (`/firearms pose`, baked into the pack for everybody). The setting
is the player's own, saved in `viewmodels.yml`, and applied at once with no pack change, because the display rig
computes the placement per player - which is why the rig is the default first person since 0.27. A gun opted out of
the rig (`anim: { mode: composite }`) cannot follow it.

## Post effects and the rig (0.27)

Since Minecraft 26.3 the item in your hand is drawn into its own "3D HUD" layer *after* the screen post effects
(`GameRenderer.render3dHud` into `hud3DTarget`, composited after `applyPostEffects`). Whatever a post effect does to
the view - night-vision goggles through `/posteffect` - the vanilla held item ignores it, which is the "rigid gun"
in the screenshot. An item_display entity is part of the world and gets every post effect, so the display rig
(ANIMATIONS.md *Display mode*) is the default for all guns: `anim.mode: display`, the plugin flips an older config
once, then `/firearms pack`. Frames mode stays available per gun. docs/VIEWMODEL.md has the troubleshooting.

0.27 also put a core shader into the pack for GPU recoil; 26.3 clients rejected it and with it the whole pack, so
0.28 carries no shaders at all. Recoil is a smooth camera movement instead (config `recoil:`).

## Aiming on the rig: H and A (0.29)

On the display rig every part is an `item_display` whose transformation the server sets and the client
interpolates (position and scale linearly, rotation as a quaternion), so nothing about placement ever needs a pack
change: `/viewmodel` moves it live, and so does aiming. Each player has their own hip pose **H** = the gun's
first-person pose plus their `/viewmodel` offset. The aim pose **A** is the same for everyone: the end of the
model's `aim` clip plus the gun's `aim-pose` from guns.yml, with no player offset at all, so a customised H never
moves the shared sight line. Hold right-click and the client blends every part from wherever it is to A over
`display.rig.aim-ticks`; release and it blends back to H. Where A sits for every gun is `display.rig.aim-hand`
(un-zoomed view units; the default puts an M4's sights on the crosshair with the gun below the eye line, verified
on a client); aiming also drops the model's hip cant (`aim-straight`) and compensates the field-of-view zoom, so the
rig keeps its screen size. Set A in game, live: `/firearms pose <gun> aim offset
<right> <up> <forward> | rotate <x> <y> <z> | scale <s> | reset` (sixteenths of a block, degrees); it is written to
guns.yml `aim-pose` and applied to every rig at once, no rebuild. Animations work the same way: every clip is a pose
per tick sent to the rig and blended by the client, no frame models in the pack (ANIMATIONS.md *Display mode*).

Right-click during an inspect no longer stops the inspect (0.35, `aim.cancels-inspect`): the inspect keeps playing while
the gun glides onto the sights. A reload started while aiming keeps the aim (the clip plays, the gun snaps back onto the
sight); a reload started from the hip cannot be aimed through until it is done. On the sights the gun is dead still
(0.36, `sway.aim-multiplier` 0): no breathing, no walk or run sway; reload and inspect still play.

## 0.43: procedural carpet blood, the unconscious state

**Blood puddles are procedural and large** (`ProceduralBloodPackBuilder`, `SingleEntityBloodPuddleManager`). A shot makes a puddle
`blood.procedural.initial-scale` (1.8) blocks across at once. Every shot player bleeds (`bleed-ticks`, refreshed per hit, kept up while
unconscious) and sheds blood under themselves; blood within `merge-radius` of a puddle on the same level feeds that puddle - ONE display
entity, never a second - whose scale eases over 8 ticks toward `max-scale` (4.2), centre creeping toward the source, and whose
`ITEM_MODEL` component alone is switched to the next of 5 texture stages when its size crosses a fifth. The textures (16 families x
`stage_0..4`, 64 px) are synthesised at pack time from `plugins/Firearms/textures/blood_base/blood_core.png`, `blood_mid.png` and
optional `blood_edge.png` (square colours; defaults are written when the folder is empty - edit and rebuild the pack): seeded metaballs
+ value noise + tendrils + droplets, one shape field per family, thresholded lower and enveloped wider per stage, so stage k+1 is
stage k spreading. Models are a flat up quad at y 0.05 with an item definition per texture; no viewmodel-shader marker, no tint. Surface:
the host block's real collision top + 0.003, fluids rejected; the puddle goes when its floor block is broken. Cap and lifetime are the 0.42
keys `max-active-blood-decals` (200) and `blood-lifetime-seconds` (300). Wall streaks are unchanged.
Deviation from the spec's wording: the display gets explicit translation / rotation / scale components (Bukkit `Transformation`), not
`setTransformationMatrix`: the server splits a matrix with an SVD whose two rotation halves can flip between updates (the 0.41
spinning-parts bug), and a puddle's scale is exactly the degenerate case; and no `shade: false` (the key does not exist in 26.3).

**Unconscious state** (`UnconsciousStateManager`, `JoltRagdollBridge`; config `unconscious:`). Triggers: health at or under
`health-threshold` after a hit, `hit-shock-threshold` hits in `hit-shock-window-seconds`, or a lethal non-head shot (the lethal buffer sets
`downed-health` instead; cooldown; a headshot always kills). For `duration-seconds` the player has no actions at all (events cancelled,
rig stowed, the held stack untouched, so ammo / attachments / `weapon_instance_uuid` are as they were and the rig returns by itself
after waking), sees darkness, and a ragdoll body lies where they fell: JoltRagdolls' physics body with the real player hidden and their
camera riding its head, or - without it - the player lying prone, visible. Two pooled Interaction hitboxes (head, body; axis-aligned
stand-ins for the prone body) follow the ragdoll every tick and are what bullets and grenades hit; the hit lands on the real player's
health (`unconscious-damage-multiplier`, zones and armour as normal), so they can be finished: at 0 the ragdoll is removed first (no second
body), the player is put at its final position and dies, credited to the shooter. Waking (timer or `/fa revive`) puts the player at the
ragdoll's exact final position, moved at most 1 block up / 0.5 sideways (120 candidates, no lava, never under the world) to a spot a
0.6 x 1.8 x 0.6 body fits, with `wake-health` and slowness. `/fa down [player]`, `/fa revive [player]`. Quit / kick / world unload /
disable remove the ragdoll and hitboxes and restore visibility (`kill-on-unconscious-disconnect`).
JoltRagdolls' API was not available here: the bridge finds its spawn / position / head / impulse / despawn methods by name and parameter
types, logs what it picked at startup (`Unconscious state: ...`) and falls back to the prone pose when it finds no spawn + position
method; `joltragdolls.*-method` names force a pick.

## 0.42: shields without posture, live stance editing, single-entity blood, Shadertoy shaders, the flash on the barrel

**Shields keep the sway, lose the posture.** The animator now composes TWO layers per player: the gun's (idle / sprint carry /
crouch cant / stance / sights / inspect offsets, camera lead, walk / run sway) and the shield's (camera lead and the same
walk / run / breathing sway only). A shield never takes the sprint carry (the sideways pull-in while running) or the crouch cant
(the side roll), whatever the gun in the other hand does. Guns keep both.

**`/fa anim` - every stance state editable live.** `IDLE` (a static hip adjustment, `sway.idle.offset / rotation`), `CROUCH`
(`sway.cant.offset / rotation`; no rotation key = the 0.39 roll of `cant.degrees`), `RUN` (`sway.sprint.*`), `ADS` (`sway.ads.*`, added on
top of the aim-pose while on the sights) and `INSPECT_OFFSET` (`sway.inspect.*`, held while an inspect clip plays). Offsets are
blocks (right, up, back), rotations degrees (pitch, yaw, roll). `/fa anim offset|rotate <weapon|default> <state> ...` writes the
value (a gun: guns.yml `guns.<id>.sway.<key>`, a shield: shields.yml, `default`: config.yml `sway.<key>`) and re-sends every rig
at once; `info` prints the effective values and their source; `reset` removes the weapon's own value. A shield only accepts `IDLE`.

**Single-entity blood**: see "Hits, blood, vests, grenades".

**Shadertoy shaders.** Drop Shadertoy Image shaders into `plugins/Firearms/shaders/` (`ads/`, `flashlight/`; four samples are written
on the first start) and `/firearms pack` translates each (`ShadertoyToMinecraftTranslator`) into a `#version 330` post shader plus
`shaders.levels` post effects `firearms:st_<id>_1..N`. Mapping: `iResolution` = vec3(OutSize, 1), `iTime` = GameTime * 1200,
`iChannel0` = the rendered frame, `fragCoord` = texCoord * OutSize (also `gl_FragCoord`), `iMouse` = the screen centre; `texture(iChannel0, uv)`
clamps its uv; `Intensity` (alias `iStrength`) is the fade, the result is mixed over the untouched frame by it. Reported line by line and
not supported: `iChannel1-3`, `Buffer A-D`, `#version` / `#extension` lines, a user `main()`. `uniform float|int|vec2|vec3|vec4 x;`
become effect values (0, or `// @uniform x = 0.5`). guns.yml `ads-shader: "thermal_scope.glsl"`, a SIGHT attachment's `ads-shader`
(wins), `flashlight-shader` on a flashlight gun or a SIDE light. Activation channel: the player's server-side post effect list (the one
the flashbang and flashlight look use). A post effect cannot read plugin state, so `PostEffectTriggerController` steps a smoothed 0..1
(the aim progress, the light's on-progress) through the N effects: a fade in, and the effect is removed in the very tick the player
leaves the sights, swaps weapon, dies or quits. With glslang installed (`shaders.glslang`, `GLSLANG` env or the PATH) the pack
build compiles every translated shader and skips one that fails.

**The muzzle flash.** The flash part exists only in the first `flash.window-ticks` (2) ticks of a `fire` clip - never while idle,
walking, running, inspecting, reloading, or between shots. Those ticks it is hung on the live barrel locator (the mounted
barrel attachment's own tip when there is one): the flash's rotation and the offset of its pivot are read against the barrel's part at
the first flash frame, then follow that part's live matrix, in the same packet bundle as the receiver. The generated flash cube used to
ride the ROOT bone, which does not move with the recoil - that was the cube left behind in the air.

## 0.41: the glitching parts, the flying flash cube, the mistranslated model; shields as rig models

**Parts spinning during animations** (the rifle's hand bones, anything that turns past 180 degrees): the server built the
display transformation from our matrix with `Transformation(Matrix4f)`, an SVD that splits the rotation into a LEFT and a
RIGHT part around the scale. For the same physical pose that split can come out differently from one tick to the next
(the axes of a non-uniform scale permute, the pair swaps), and the client interpolates the four components separately -
between two such frames a part wheeled round on its own. Every rig matrix is a rotation times a per-axis scale, so the
split is unambiguous: 0.41 decomposes it itself (`TransformComponents`: rotation = the normalised columns, scale = their
lengths, mirror into the x scale, right rotation identity) and sends the components. A sheared matrix (a non-uniform bone
scale under a rotated child, rare) falls back to the matrix path.

**The flying flash cube, the cartridge shooting out of the barrel**: a hidden part (the flash off its frame, the bullet a
reload scales in, the beam of a lamp that is off) was sent as "scale 0 at the rig's origin" - the camera - and blended over
the tick, so a part appearing lerped from the eye to its place and a part vanishing flew back. Now a hidden part stays
where it last was at scale 0, and every change of visibility goes out with interpolation 0.

**The whole gun off its hand** (big TaCZ exports): a model outside the Java range [-16, 32] is scaled AND shifted so its
centre lands on (8,8,8); the display translation (written for the original coordinates) was corrected for the scale only.
0.41 folds the shift into every display translation: `tr' = tr - R·S(sc/S)·D`, `D = SH + 8(S - 1)` (pack report: "fit shift").
If the shotgun still looks wrong after this, send the .bbmodel - it was never on this machine.

**Shields are rig models** (shields.yml, `/firearms models` lists them). The 0.38 overlay with config poses is gone: a
shield's .bbmodel is converted exactly like a gun's (display mode, parts, clips, poses.bin), drawn by the rig in the OFF
hand next to a gun (a second rig with its own spacer) or in the MAIN hand on its own, swayed with the gun by the animator
(walk, run, crouch roll - one body), with the model's own `walk` / `run` / `idle` loops. Drawing it plays its equip animation,
`equip_gun` next to a gun and `equip` alone, stretched to `equip-seconds`, during which it cannot be raised. The raise is the
rig's hip-to-aim move between `lowered-hand` and `raised-hand` with `raised-pose` on top (edit live with `/firearms shieldpose`);
`lowered-pose` / `lean-pose` are an extra layer. A shield without a model gets a generated placeholder .bbmodel (board, handle,
the three clips) in models/shields/ to replace. **Pairing**: a gun may be held with a shield only while its weight WITH its
attachments (`weight` in attachments.yml stats) is at most `shield.max-gun-weight` (now 3 kg: pistol and SMG yes, rifle no);
the walk-speed penalty counts attachment weight too. **Alone**: a shield in either hand without a gun covers
`coverage-alone-degrees` (wider) and lets nothing through.

## 0.38: shields, flashlights, attachments, helmets and SCP:CB vests, indoor reverb, the rig watchdog

**The gun that stayed behind** ("when walking or running the gun may stop moving with the player and stay in one
position"). Found in the 26.3 client: `ClientLevel.tickPassenger` moves a passenger with its vehicle only while that
passenger is in the client's ticking-entity list - `passenger instanceof Player || tickingEntities.contains(passenger)`.
A rig part whose last chunk section stopped ticking (a teleport, a respawn, a chunk the client dropped and read again,
a world change) is never repositioned again and hangs where the player was. The server cannot see the client's lists,
so the rig now has a **watchdog**: it is re-mounted every `display.rig.remount-ticks` (the two riding packets, nothing
visible), re-spawned under its own entity ids every `display.rig.respawn-seconds` while nothing is playing, and at once
after a teleport, respawn, world change or mounting a vehicle (`PlayerTeleportEvent`, `PlayerRespawnEvent`,
`PlayerChangedWorldEvent`, `EntityMountEvent`). A respawned part shows its current transform at once (no blend), so it
only happens between clips.

**Crouch - nothing moves.** The crouch cant of 0.35-0.37 is gone: Shift applies no rotation and no offset at all
(`sway.cant` is ignored). What is left is the client's own camera glide, and that is now started where the client's
camera already is: `Player.tick` runs `updatePlayerPose` on the client too (verified), so the client's camera begins
its "half the remaining way per tick" slide half a ping before the server hears of the crouch, and our compensation
lands half a ping after that - the mirror is started `ping/50` steps in (`display.rig.glide-ping-compensation`). Before,
the compensation lifted the gun to where the camera had been and it bobbed back down. The remaining movement is the
one round trip during which the client's passenger point has dropped and our shift has not arrived yet; a server cannot
remove that (the client decides its own pose).

**Shields** (`shields.yml`, config `shield:`). A shield item goes into the OFF hand next to a gun (any gun up to
`shield.max-gun-weight` kg) or alone in a hand. Right-click raises / lowers it (`shield.raise: toggle`, or `hold`). Raised,
the gun is pulled down behind it (the shield's `gun.raised` pose, the animator's new stance layer) and cannot fire; **Q
leans** the gun out past the shield's edge (`gun.lean`) to fire; F ends the lean and the gun goes back behind the shield
to reload. Why Q: the 26.3 client tells the server about the drop key (a drop packet, cancelled here) and nothing about E.
Holding Q is a stream of drop packets after the keyboard's ~0.5 s repeat delay (`KeyboardHandler.keyPress` clicks the key
mapping on GLFW REPEAT too, verified), so the lean is held while they come and released `shield.lean.release-ticks` after
they stop; a tap toggles it (`shield.lean.mode: hybrid`; `hold` and `toggle` are the pure forms). A raised shield stops
every bullet, melee hit and projectile arriving inside `coverage-degrees` of the holder's facing; each costs durability
(a bullet: its round's `ap`), at 0 the shield breaks. The first-person shield is one more display riding the rig's spacer,
from a copy of the shield model whose faces carry the rig marker, so it sits in the same depth slice as the gun and,
being nearer, **hides the gun behind it** - no clipping through. Poses are tuned live: `/firearms shieldpose <shield>
lowered|raised|lean|gun-raised|gun-lean offset|rotate|scale ...`. Others see the shield item in the off hand (raised or
not - the vanilla player model has no raised pose for it).

**Flashlights** (`guns.yml kind: flashlight`, config `flashlight:`). Drawn and swayed exactly like a gun (its own
.bbmodel, the rig, camera lead, the model's own walk / run / idle loops), left-click switches it. On, the world is lit by
client-side LIGHT blocks: the beam leaves the model's `barrel` locator along a **smoothed** look direction (it lags a
turn by `smoothing-ticks` and settles, like a torch in a hand), the air cell before what it hits gets light `level` (less
with distance), a cross of cells spills on the struck face, one or two cells along the beam light the near ground; only
air cells, undone when the beam moves on or the light goes off. The model's `beam` parts (a translucent cone) show full
bright while on, its `lens` parts light up, and a post effect darkens the edge of the holder's view a little, warms
the centre and (0.39.1) lays a soft cone of glare over the middle of the view where the beam points (`flashlight.post-effect`,
`flashlight.post.cone`). A core shader cannot do the cone: nothing in a core shader knows whether a flashlight is on.

**Locomotion loops** (`anim.loops`). Clips named `walk`, `run`, `idle` in any .bbmodel loop on their own: run while
sprinting, walk while moving, idle while standing; any other clip interrupts them; not on the sights.

**Attachments** (`attachments.yml`, config `attachments:`). Four slots - barrel, grip, sight, stock. The weapon
.bbmodel names its mounts with locators `locator_barrel` / `locator_grip` / `locator_sight` / `locator_stock` (or
`mount_sight`, `sight_mount`, `rail_optic`, an empty group of such a name) on the bone that carries them; the attachment
.bbmodel (`models/attachments/<x>.bbmodel`) has a locator `attach` at its connection point, pointing -Z like a gun. The rig
lays the attachment's snap frame onto the mount frame every tick - `T_att = T_bone(t) · T(mount) · T(attach)^-1` - on the
live bone, in the same packet bundle as the gun's parts, so it cannot lag or float; its model is tinted with the rig
marker like every part. A barrel attachment with its own `barrel` locator moves the shot's origin, tracer and flash to its
tip. Stats are multiplicative deltas on recoil, side recoil, spread, sway, loudness, plus pitch, aim ticks, `flash: false`
and a shot `sound-suffix` (`_suppressed` plays `<shot>_suppressed` when the pack has it). The menu is
`/firearms attachments` with the gun in hand: a 26.3 dialog with one dropdown per slot (what is mounted + every compatible
attachment in the inventory) and the loadout's stat preview; Apply moves items between inventory and gun and the rig
re-attaches at once. **0.40:** six slots (BARREL, GRIP, SIGHT, STOCK, SIDE, AMMO_CONVERSION), per-weapon `allowed-slots`, stock parts (`default-attachments`), rail flashlights, caliber kits - see `ATTACHMENTS_AND_MODELS_GUIDE.md`. **NxGUI:** no NxGUI API exists on this build, so the menu is the server's own dialog; the plugin
soft-depends on NxGUI and logs when it is present.

**Helmets and SCP:CB vests** (`config.yml helmets:` / `armor:`). Vests give NO extra health any more. A vest covers the
TORSO only: a bullet into the body zone is stopped when its `ap` (mags.yml ammo) is at most the vest's `class`; the vest
loses `ap` points of its `shots` (the item's durability bar) and is destroyed at 0 (kevlar-shred sound, item removed).
**Arms** are a new hit zone (`damage.zones.arm-lateral`: a body-band hit that far from the body's centre line, across its
facing) - arms, legs and the head are bare whatever is worn. Helmets are custom .bbmodels worn in the head slot (the
client draws a head-slot item without an armour texture as its item model, Display > Head places it): `bulletproof: true`
stops head shots up to its class the same way; `bulletproof: false` (hard hat, cap, hazmat hood) lets bullets through at
full damage but takes `protection` off melee, falls, contact, wall impacts and explosions. Old vests in inventories are
rewritten on the player's next join (the health modifier removed).

**Indoor reverb** (`acoustics:`). A fan of short rays from the shooter's head (up, four 45 degrees up, eight level)
measures how enclosed the space is; indoors the shot plays `<sound>_reverb` - an .ogg of that name next to the original,
or the one `/firearms pack` renders with **ffmpeg** when the server has it (cached in `plugins/Firearms/cache/reverb/`).
A vanilla sound has no variant: indoors it gets one or two quiet lower echoes a few ticks later instead.

**Also:** real Blockbench locators are now scaled and shifted with an oversized model like the cubes (0.37 only did it
for empty-bone locators). poses.bin is `FPOSES3` (locator frames). The plugin compiles against the 26.3 Paper API now.

## 0.37: strict viewmodel marker, camera lead, locators, brass from the model

**The shader leak.** 0.36 treated every opaque vertex within two blocks of the camera as the rig (the skin hands could
not carry the alpha marker). That caught blood puddles, ground items and blocks next to the camera too: they were
un-bobbed (so they swayed against the world as you walked) and depth-compressed (so they showed through walls and
players). 0.37 gates strictly: a vertex is the rig ONLY with a marker - tint alpha 254 (every rig part model), or for the
hands the **hand marker**: the plugin writes every skin colour it puts on the gun with its three low bits per channel set
to a fixed pattern (R ..101, G ..010, B ..101 - at most 7/255 off the real colour, invisible) and the shader reads that
pattern back, within two blocks. Everything else runs the vanilla line `gl_Position = ProjMat * ModelViewMat * Position`
verbatim. `/firearms pack` rebuilds the shader; the hand colours are rewritten when a gun is next selected.

**Crouch.** The 26.3 client does not jump its camera to the new eye height when the pose changes: `Camera.tick` moves
it half the remaining way every tick (about nine ticks for the 0.35-block crouch). The rig's origin (the spacer: the
pose's eye) jumped at once, so for those ticks the gun turned about a point below (crouching) or above (standing up)
the camera - the old pitch sway and the dip, back whenever Shift was pressed. The server now mirrors that glide and
shifts the parts by it in the camera frame (`display.rig.crouch-glide`); the parts blend over one tick, so the gun rides
the camera down and up. The crouch cant itself is unchanged: a roll about the view axis at the hand point, no pitch.

**Camera lead** (`sway.camera-lead`). The camera's angular velocity (degrees per tick, smoothed, the recoil the plugin
itself sent subtracted) drives a lead rotation that points the gun a little AHEAD into the turn - a soft clamp,
`tanh(omega * sensitivity) * max-degrees` (6 degrees at the hip) - and settles back to centre with an exponential decay
once the mouse stops, rising over 2 ticks and settling over 5. On the sights the vertical lead is exactly zero and the
horizontal one is a subtle 1.5 degrees under ordinary tracking, growing with the yaw speed to a cap of 5 on a flick, with
a little roll into the turn. A flick also charges a **rotational instability** (0..1, draining over 8 ticks) that widens
the spread of a shot fired meanwhile (`accuracy.flick-penalty`, 4 degrees x instability). The lead is one more layer of
the compositor - stance (sprint carry) x crouch cant x camera lead x locomotion sway, about the hand point, in front of
the hip-to-sights chain and the clip pose - so it never cancels a reload, an inspect or the aim transition.

**Locators** (`locators.enabled`). A Blockbench locator named `barrel` (or `muzzle`, `muzzle_point`, `muzzle_pos`...)
in the weapon .bbmodel is where shots, the tracer and the flash light leave; one named `shell_eject` (or
`ejection_port`, `shell`, `eject`, `casing`...) is where the brass pops out. An EMPTY bone of that name works too (TaCZ
exports have `muzzle_pos` and `shell`). `/firearms pack` carries each locator into the frame of the rig part that owns
it (models/poses.bin), and every shot the plugin multiplies it through the part's matrix of the pose on screen, the
hip-to-sights chain, the sway / cant / lead layers and the camera into the world (`WeaponBallisticsOriginSolver`) - so
the bullet, the tracer and the brass come from the barrel and the port the player actually sees, mid-reload, crouched
or on the sights. The barrel origin is wall-guarded (a barrel in a block is pulled back to the eye side of it) and the
ray converges onto the crosshair - it is aimed at the point the eye's ray reaches - so the hit lands where you look
whatever the gun's pose (`ballistics.origin: eye` restores the 0.36 ray). `/firearms rig` lists the locators.

**Brass and flash from the model** (`casings.from-model`). Cubes in a bone named `shell_casing`, `bullet_casing`,
`casing`, `shell`, `cartridge` or `brass` are left out of the rig and compiled, with the weapon's own embedded textures,
into the gun's casing item (`<model>__casing`, scaled so its longest edge is `casings.model-length-px`); `Casings` spawns
exactly that model at the port and throws it along the port's right-upward normal (`casings.eject-local`). Without brass
in the model the old `models/<model>_casing.bbmodel` / guns.yml `casing:` / placeholder chain stands. The muzzle flash
has been the model's own `flash` / `muzzle_flash` cubes since 0.21; 0.37 draws that part full bright (`flash.fullbright`)
and turns it by a random angle about the barrel on every shot (`flash.random-roll`). The generated flash cube and
`models/muzzle_flash.png` remain only for a model without a flash of its own.

**Blood and bullet holes.** (0.37 fitted blood TILES to their footprint; since 0.42 a puddle is one entity that shrinks until its rim
is supported, see "Hits, blood" below.) A bullet into water or lava is a splash, never a hole; the hole's surface is
resolved again with `FluidCollisionMode.NEVER` from the impact along the bullet, and a face under water gets none unless
`craters.underwater` is true.

## No gun in walls, no vanilla bobbing: the viewmodel shader (0.36)

The rig is drawn at its real size (`display.rig.scale` 1.0); the 0.31-0.35 wall shrink is gone. Instead the pack carries
one core shader, `assets/minecraft/shaders/core/item.vsh` (`pack.viewmodel-shader`), the vanilla 26.3 file with an
addition for the rig's vertices - recognised by the tint alpha 254 that every rig part model carries as its `dye` tint
default; a gun in anyone else's hands is marked 253 and never touched, the skin hands (whose per-pixel tints the client
forces opaque) are caught by being nearer than 2 blocks:

- **depth partition** - clip-space x, y and w stay exactly vanilla (same picture, same size, same perspective) and only z
  is squeezed into the front 5 % of the depth buffer, so no wall, door or block is ever drawn over the gun while the
  gun's own parts keep their depth order (receiver over magazine over hands). Both depth conventions the client uses
  (0..1 with clip control, -1..1 without) are detected from the projection matrix.
- **no view bobbing on the gun** - the 26.3 client multiplies its view bobbing into the *projection* matrix
  (`GameRenderer.renderLevel`); the shader rebuilds the plain perspective from it (the bob is a translation, a roll and
  a pitch with a known structure) and projects the rig with that, so the gun stays pinned to the screen while the world
  bobs - exactly, every frame, on the client. A player whose client has View Bobbing *off* has no bob folded in and
  nothing happens; a damage tilt or nausea does not have the bob's shape and is left alone (the gun then follows the
  camera like the world). `sway.stabilizer.mode: server` is the 0.35 server-side estimate for a pack without the shader.

The bullet ray always starts at the eye, and the visible muzzle (tracer start, flash light) is pulled back to just in
front of the first block between the eye and the barrel (`Ballistics.muzzleGuard`): a barrel in a wall never shoots
through it. The shader is the vanilla file plus the addition and was compiled with glslang as the 26.3 client compiles
it (SPIR-V) under every define set the client uses - one failing core shader makes a client drop every server pack,
which is why 0.28 removed the 0.27 shader. `pack.viewmodel-shader: false` leaves it out (then the gun can show through
walls again; `display.rig.scale` below 1 shrinks the whole rig uniformly about the eye if you want the old look).

Walk and run sway are the plugin's own (config `sway:`, 0.35). A player whose client has View Bobbing off can switch
them off for themselves with `/viewmodel bobbing off` (or `/firearms bobbing off`) - a server cannot read that client
option; aiming, the crouch cant, reload and inspect are unchanged.

## Flashbang (0.27; post effects since 0.35)

`grenades.yml kind: flash`: everyone within `radius` with a line of sight gets a white screen, strongest near and
facing it, fading over `duration` seconds (scaled by how hard it hit; nothing through a wall; a turned back takes a
third). Two layers, `flashbang.mode` in config.yml:

- `post` (0.35, Paper 26.3): the pack carries 24 **post effects** `firearms:flash_1..24` and one post shader
  (`assets/firearms/shaders/post/flashbang.fsh`: white-out, a 13-tap blur, drained colour and a soft bloom). A hit
  picks the level of its strength and the plugin steps the player's effect down tick by tick (`/posteffect`-style
  per-player effects, only our own ids are added and removed, so night vision from other plugins stays). The white
  goes first, the blur and the grey "ringing" last for the tail (`flashbang.tail`). A post effect runs over the world
  frame: the hotbar and chat stay readable, and the gun on the display rig is washed out with the world. It is a
  **post** shader, not a core shader - a mistake in it cannot make the client drop the pack.
- `title`: one glyph of the pack's `firearms:flash` font - a 1024x512 white bitmap the client draws 4x as a title, so
  it covers any screen including the HUD - and the title's own fade-out does the fading (`flashbang.hold-ticks`). The
  only layer on a server without per-player post effects.
- `both` (default): the title's hard white on top of the post effect's tail.

Test on one player from the console: `/firearms flash <player> [intensity 0-1] [seconds]`.

## The experimental gun (0.27)

`experimental` in guns.yml is where new features are tried first: `fire-detect: rhythm` and `shake:`.
`/firearms give experimental`; model it as `models/experimental.bbmodel` (a placeholder until then). Nothing on it is
promised to the other guns before it has been seen working.

## Tap or hold - what the server can actually see (the barrier-free trigger, 0.36)

The Minecraft client tells the server about the left button like this: one swing (and a `PlayerInteract`) when the
button goes DOWN on air or on an entity, and *nothing at all* while it stays down. Only when the crosshair is on a
block does the client keep sending - a swing every tick plus `START_DESTROY_BLOCK` when the button goes down and
`ABORT_DESTROY_BLOCK` the instant it comes up (or the crosshair leaves the block) - because it is mining. Verified in
the 26.3 client (`Minecraft.continueAttack`, `MultiPlayerGameMode`): there is no "button released" packet for air,
and every attack click is ignored while an item is in use, which is why a right-click *consumable* cannot be the aim
(the gun could not fire while aiming).

Since 0.36 the plugin reads that mining stream as a proper **trigger state machine** (`BarrierFreeTriggerController`):
`START_DESTROY` / a left click = press (shot 1 on that tick), each swing = sustain, `ABORT_DESTROY` = release, a hotbar
change / drop / inventory / death = a hard release. A one-tick gap between two cells is bridged (`hold.abort-grace-ticks`
2), a lost swing or two by `hold.momentum-ticks` (3); a real release costs at most one more shot. An AUTO gun fires at
its rate for as long as the trigger reads held, a SEMI gun once per press.

To keep a block under the crosshair the player is shown - client side only, by block-change packets, never in the
world - a **zero-collision envelope**: a multiface block (`hold.block: sculk_vein`) with every face set is a hollow cube
the client's raycast hits while players, mobs and bullets pass straight through. The solid barrier of 0.33-0.35 (which
pushed players and forced the crawl pose when it got too close) is gone; `hold.block: barrier` brings it back. The pack
removes the block's model and silences its hit sound (`hold.hide-block`), so **every sculk vein on the server is
invisible** to players with the pack - sculk veins are deep-dark decoration; choose `glow_lichen` only on a map
without glow lichen lights. Block break speed is multiplied by 0 while any gun is held (`hold.break-speed-zero`): no
cracks, no hit particles, nothing ever breaks, and the stream never ends on its own (replaces the hidden Mining Fatigue).

Two placements, `hold.mode`:

- `ahead` (default): a 3x3x3 cluster `hold.distance` (7) blocks out on the crosshair plus clusters along the arc a
  turning crosshair will sweep, re-sent every `hold.refresh-ticks`; a nearer real block is mined instead, an entity
  under the crosshair gets a cell just in front of it. The only visible trace is the thin outline of one block face 7
  blocks out. A target nearer than ~1.8 blocks cannot be held on (the cell would sit at your nose).
- `shell`: the 26 blocks around your head (`hold.shell-radius` 1) with their outward faces set - an envelope 1-2 blocks
  out that no flick can miss. Its outline would be drawn across the screen, so the pack then also carries a lines shader
  that clips block outlines nearer than 2.6 blocks (`hold.shell-hide-outline`). A target inside the shell cannot be held
  on. Try it on a test server first.
- `off`: tap-fire only.

`fire-detect: rhythm` per gun stays as the no-envelope alternative: a second tap within `hold.rhythm-window-ticks` (6 =
300 ms) is read as "held" and the gun keeps firing while taps keep coming; a long hold is one shot. `/firearms hold`
shows the mode and whether your trigger reads held right now.

Right-click (aim) is detected as before: the charged crossbow never starts a use, the client re-sends the use packet
every 4 ticks while the button is down, and `aim.hold-timeout-ticks` without one is the release.

## Commands

| Command | Does |
| --- | --- |
| `/firearms list` | every gun, magazine, round, vest and grenade id |
| `/firearms give <id> [amount] [player]` | give an item |
| `/viewmodel <right> <up> <forward>` | your own gun offset on screen, every gun, -5..5 (sixteenths of a block); `reset`, `show` |
| `/firearms pack` | build the resource pack from `models/` and deliver it |
| `/firearms check` | build without writing: just the warnings |
| `/firearms pose <gun> [state] offset|rotate|scale|reset ...` | where the gun sits per display state (first, third, gui, ground, fixed, head) |
| `/firearms clips <model>` | which animation clips the pack baked for a model |
| `/firearms models` | which model files are expected and found |
| `/firearms host` | pack delivery status |
| `/firearms rig` | why `/viewmodel` does or does not move the held gun: six checks, see docs/VIEWMODEL.md |
| `/firearms pose <gun> aim offset|rotate|scale|reset ...` | the rig's shared aim state A, applied live |
| `/firearms bobbing on|off`, `/viewmodel bobbing on|off` | your own switch: off = your client has View Bobbing off, no walk / run sway on your gun |
| `/firearms hold` | how the held trigger is read on this server and whether yours reads held right now |
| `/firearms aimpose <gun> <right> <up> <forward>` | the same, shaped like `/viewmodel`: everyone's aim placement of that gun, sixteenths of a block, live |
| `/firearms aim <player> on|off`, `/firearms fire <player>` | testing from the console: hold the sight, fire one shot |
| `/viewmodel <player> ...` | admins: set another player's offset |
| `/fa anim offset <weapon|default> <state> <x> <y> <z>` | 0.42: the stance state's translation (blocks: right, up, back; `~` keeps, `~0.02` adds), live, saved to guns.yml / shields.yml / config.yml |
| `/fa anim rotate <weapon|default> <state> <pitch> <yaw> <roll>` | the same for the rotation (degrees). States: `IDLE`, `CROUCH`, `RUN`, `ADS`, `INSPECT_OFFSET`; weapon: a gun / shield id, `held`, `default` |
| `/fa anim info|reset <weapon|default> <state>` | print the effective values and where they come from / go back to the default |
| `/firearms blood splash [x y z dx dy dz [volume]]`, `info`, `clear` | 0.42: test and tidy the blood decals (a player with no numbers splashes along their crosshair) |
| `/firearms reload` | re-read the configs (and the shaders/ folder) |

Permissions: `firearms.use` (default), `firearms.give` and `firearms.admin` (ops).

## guns.yml

One entry per gun. The important keys:

| Key | Meaning |
| --- | --- |
| `name`, `model` | display name; the `.bbmodel` file name |
| `fire-mode` | `semi` or `auto` (fixed per gun) |
| `fire-rate`, `damage`, `pellets` | rounds per second, damage per round, rounds per trigger pull |
| `magazine`, `mag` | capacity and the magazine ids it accepts |
| `reload-seconds` | reload time used when the clip length is not (config `reload.use-clip-length`) |
| `accuracy`, `aim-accuracy`, `recoil` | hip spread, aimed spread (degrees), vertical kick |
| `hitscan-range`, `range`, `falloff-min` | instant-hit distance, maximum distance, damage multiplier at the end |
| `weight` | walk-speed penalty while held |
| `sound`, `reload-sound`, `equip-sound`, `empty-sound` | sound ids (Minecraft or `firearms:<file>`) |
| `muzzle`, `flash`, `casing`, `eject` | where the tracer starts, the baked flash cube, casing model and ejection |
| `display` | per display-state pose, written by `/firearms pose` |
| `anim-names`, `anim` | per-gun clip keywords and frame counts |

The file's header comments document every key.

## Models and animations

A gun model is a Blockbench file (4.x or 5) with groups. Every animated group becomes its own sub-model whose
display transform carries its exact pose per frame, cubes rotated by angles a Java element cannot hold get their
rotation from a display transform too (nothing is rounded), every animation is baked into frames, and the pack
selects the frames only for first person: third person, the ground, item frames and the GUI show the rest pose
without hands or flash. Vanilla cannot interpolate between item models, so frames are the only way; 0.21 stores
them as one file per distinct part pose, holds unchanged frames and samples inspect clips at 10 fps
(`anim.fps`), which brought the team's rifle+shotgun pack from 227 MB to 42 MB as is and 21 MB with the per-gun skip and hide
lists below (ANIMATIONS.md explains).

Two first-person modes (`anim.mode`, per gun `anim: { mode: ... }`): `composite` swaps baked frames of the held item
(works like vanilla, 20 fps at most, every frame costs client memory); `display` draws the gun as a rig of
client-side item_display entities that the client interpolates itself (smooth at any frame rate, tiny pack, but a
world entity: clips into walls, scales with FOV, visible in F5 to the player). ANIMATIONS.md has the details.

Gun packs converted from other systems (TaCZ and the like) carry every attachment variant and every fire-mode
variant of each animation. Per gun in guns.yml: `hide-groups: [mag_extended_1, stock_folded*]` leaves groups
out (the pack report lists them), `skip-animations: ["*_semi*"]` leaves animations out, and an animation named
`static_idle` is used as the base pose under everything (scale 0 hides a group).

Animation names map to clips by keywords (`anim.names` in config.yml, per gun `anim-names` in guns.yml):

| Clip | Keywords | Plays |
| --- | --- | --- |
| fire | fire, shoot, shot, recoil | every shot |
| reload | reload, rel, mag | reload (variants: see ANIMATIONS.md) |
| equip | equip, draw, deploy, pull, ready | when the gun is selected |
| pump | pump, rack, cock, bolt, cycle | pump-action guns between shots |
| inspect | inspect, look, check | F with a full gun (variants) |
| aim | aim, ads, scope, aiming, sight | its end pose is shown while aiming |

Knockback (0.22): every shot pushes the shooter back a little against the aim, per gun `knockback` in guns.yml
(blocks per tick per shot, default `knockback.default` 0.08, halved while aiming). It is added to the player's own
motion, so a sprinting player keeps sprinting and only loses a touch of speed for a tick. The stat shows in the gun's
lore next to recoil (scale `stats.max.knockback`); guns already in inventories get the new lore when re-given.

Details, hands painted with the player's skin, sound keyframes and the reload/inspect variant rules are in
[ANIMATIONS.md](ANIMATIONS.md) and [HANDS.md](HANDS.md).

`/firearms pack` prints what it could not do: frames missing from the pack, clips cut by `anim.max-frames`, parts
beyond the client's 80 px display limit, cubes hidden in Blockbench, cubes too large to fit after scaling, and a
self-check that compares every cube's final position with where Blockbench has it. A warning that names a part is
the thing to send along with the model file.

## Hits, blood, vests, grenades

- Bullets are traced instantly up to `hitscan-range`, then fly on as slowing projectiles with drop. One layer of
  the blocks listed under `ballistics.pass-through` is penetrated with reduced damage.
- Hit zones: head, body and legs multipliers (`damage.zones`); vests (leather chestplates) absorb a share of body
  hits and carry their own durability.
- Blood (0.42) is ONE display entity per puddle or wall streak (the 0.35-0.41 grid of connected tiles is gone, `blood.seconds`,
  `max-cells`, `spill-depth`, `connect-step`, `footprint-fit` with it). A floor puddle lies flush on the real collision surface (full
  block, slab, stair, snow layer: `blood.surface-offset` 0.002 above the VoxelShape height) and is turned along the bullet's horizontal
  exit vector; over 15-40 ticks it grows with its anchor sliding forward along that vector (`blood.exit-shift`). It never stretches
  a texture: four generated stage models (`blood/floor_1..4`: 16, 32, 48, 64 px squares at 64 px per block) are swapped as the size passes
  a stage. A hit near a puddle (`blood.merge-radius`) feeds it - more volume, bigger size, a higher stage - instead of stacking a second
  one; a puddle shrinks until its rim lies on the same surface level all round (`blood.edge-fit`). A bullet that exits into a wall leaves an
  impact blob with a streak (`blood/wall_1..7`, 16 px wide, 16..96 px tall) that droops down the wall over 40-120 ticks - slow at first,
  then faster - until it reaches its drip length or the floor (found with a ray down the wall, so a slab counts at its real height); on
  the floor it pours into a secondary puddle at the foot of the wall that spreads away from it. Decals stay `blood-lifetime-seconds`
  (300) after the last blood fed them, turn to the `dried` textures at `blood.dry-at`, and `max-active-blood-decals` (200) caps them: the
  oldest shrinks away and its display entity is recycled (a pool of `blood.pool-size` idle displays), so entity count and TPS stay flat.
  Textures: three styles (`blood.styles`) are generated; your own go to `models/blood/<style>/floor_<k>.png` / `wall_<k>.png`
  (`/firearms pack` writes the generated ones there once to edit; README.txt in that folder). 26.3 models have no `shade` key, so the
  quad is lit by the block it lies on like any item display, like the craters.
  Other plugins: `plugin.blood().splash(world, from, dir, range, volume)`.
- Craters on blocks; shell casings fall with gravity and settle on the real surface of slabs, carpets and stairs.
- Grenades: frag, incendiary and smoke, thrown with left-click after an unpin animation.
- With RP Engine, a shot player plays a flinch emote chosen by hit zone and side (`hit-animations`).

## Troubleshooting

| Symptom | Cause and fix |
| --- | --- |
| why a client-side block for holding the trigger | the Minecraft client reports a held left button only while it is mining a block under the crosshair (clicking air or an entity sends one swing per press, holding sends nothing more - checked in the 26.3 client). A client-side block on the crosshair ray is therefore the only vanilla way to know the button is still down. Since 0.36 it is a zero-collision multiface block (sculk vein, invisible through the pack) read by a press / sustain / release state machine, not a solid barrier; `hold:` in config.yml, `/firearms hold` |
| the gun pushed me / I crawled when I walked into something invisible (0.33-0.35) | the solid client-side barrier; 0.36 uses a block with no collision box at all (`hold.block`) |
| sculk veins have vanished from the map | `hold.hide-block: true` removes the model of the trigger block (`hold.block`, sculk_vein) from the pack so the envelope is invisible - every block of that kind is. Pick another multiface block (glow_lichen, resin_clump) or set `hold.hide-block: false` and live with a visible block 7 blocks out |
| full auto stops mid-magazine while the button is still held | a cell the server overwrote with the real block (spawn protection, a protection plugin cancelling the left click) is re-sent every `hold.refresh-ticks`; the trigger bridges one-tick gaps between cells (`hold.abort-grace-ticks`) and lost swings (`hold.momentum-ticks`). A target closer than ~1.8 blocks still cannot be held on in `ahead` mode; `shell` mode never misses a flick but cannot hold on a target inside the shell |
| full auto keeps firing a moment after I let go | `hold.momentum-ticks` / `hold.abort-grace-ticks`: at most one extra shot after the client's ABORT; lower them to 1 / 1 for a snappier release at the cost of gaps when the crosshair hops between cells |
| the gun shows through walls / the pack rejects | the rig is at its real size since 0.36 and only the item core shader keeps it in front of walls: `pack.viewmodel-shader` must be true and the client must have applied the pack (`/firearms rig` line 5; the client log says "Caught error loading resourcepacks" if a core shader failed - then every server pack is dropped). The shader shipped was glslang-validated for 26.3; another pack overriding `core/item.vsh` on the same server wins over ours if it is above it |
| blood puddles / items on the ground sway as I walk or show through walls (0.36) | the 0.36 shader's two-block proximity rule; 0.37 gates strictly on the markers (`pack.viewmodel-shader`, run `/firearms pack`). If the HANDS now show through walls or bob, the hand colours were not rewritten: re-select the gun (the skin stamp changed) |
| the gun dips / sways when I crouch or stand up | the client's camera glides to the new eye height over ~9 ticks while the rig jumped; 0.37 mirrors the glide (`display.rig.crouch-glide`). A ping's worth of it remains (the server learns of the crouch a round trip late) |
| the gun leads the wrong way when I turn | `sway.camera-lead.yaw-sign` / `pitch-sign: -1` (not verified on a client yet); `camera-lead.enabled: false` turns the layer off |
| shots / casings come from the wrong place | `/firearms rig` lists the locators found; the model needs a Blockbench locator (or an empty bone) named `barrel` and one named `shell_eject` (see 0.37 above); without them guns.yml `muzzle:` / `eject:` apply |
| the gun still bobs with the world while walking | the shader removes the client's view bobbing from the rig (`sway.stabilizer.mode: shader`, needs the pack). A damage tilt is left alone on purpose. If the pack is not applied, `mode: server` gives the 0.35 server-side estimate |
| my client has View Bobbing off and the gun still sways | `/viewmodel bobbing off` (the server cannot read the client option); the plugin's walk / run sway is then zero for you |
| parts of the gun come apart for a moment when aiming in / out (before 0.33) | the client blended each part on its own; since 0.33 the server steps hip-to-aim one tick at a time with one shared transform, and every rig update is one bundle packet |
| a model or sound that is not part of any gun | put it in a SUBFOLDER of `models/` (vfx/, attachments/...): a `.bbmodel` or Blockbench "Java item" `.json` (textures as `.png` next to it) is packed as custom_model_data `vfx/<name>` (`plugin.registry().modelItem("vfx/<name>")` in code); any `.ogg` is the sound `firearms:<folders.dotted>.<name>`, e.g. `models/sounds/reload/mag_in.ogg` = `firearms:reload.mag_in`. `/firearms pack` reports both lists |
| an auto rifle fires one shot per click | guns.yml `fire-mode: "semi,auto"`: since right-click became aiming (0.19) such guns were read as semi; since 0.26 they are AUTO, and `/firearms mode` toggles the held gun between auto and semi |
| guns invisible in first person (0.27-0.29) | three stacked bugs, fixed in 0.30 and verified on a real client: the pack's `pack.mcmeta` format was rejected by 26.3, rig parts were spawned at 0,0,0, and the display frame was mirrored; see docs/VIEWMODEL.md |
| `/viewmodel` changed nothing | `/firearms rig` with the gun in hand says which link is missing; docs/VIEWMODEL.md explains why it has to be entities, not items. Before 0.27 the default was frames and the rig failed to start on 26.3; in 0.27 the pack's core shader made clients reject the whole pack. 0.28: no shaders, `anim.mode: display`, `/firearms pack` |
| the pack fails to apply on the client (0.27) | the core shader in the pack; removed in 0.28, rebuild with `/firearms pack` |
| the flashbang is only a flat white, no blur / grey tail | the player's client has the pack but the server is older than 26.3 (console warning "no per-player post effects") or `flashbang.mode: title`; 0.35 default `both` shows the post effect's tail on 26.3. The client log says "Failed to load" a post effect when the pack is missing: rebuild with `/firearms pack` |
| casings, splatters or holes glow at night | all decal and casing displays take the light of their block since 0.29 (casings) / 0.27 (decals); no fixed brightness anywhere |
| animated blood / bullet holes | a texture that is a vertical strip of square frames gets a `.png.mcmeta` automatically (frame time and interpolation from Blockbench's texture settings), or put `pool_15.png.mcmeta` next to `models/blood/pool_15.png` (or `crater.png.mcmeta` next to `crater.png`) and it is copied as is |
| the gun bobs / sways while walking, dips when crouching | 0.35: the rig composes its own sway (config `sway:`): a counter view-bob keeps the gun still on the screen while the world bobs, a figure-8 walk/run sway, idle breathing, a crouch side-cant and a sprint carry are layered on top, all blending, none replacing another. `sway.stabilizer.strength: 0` turns the counter-bob off, `sway.enabled: false` all of it |
| aiming cancels the inspect | not since 0.35: the inspect keeps playing while the gun glides onto the sights (`aim.cancels-inspect: true` for the old behaviour); the hip-to-sights time is `aim-transition-ticks` per gun |
| other players see no gun in my hands | `sway.hide-vanilla.third-person` is true: the rig is drawn only for its holder, so leave that off |
| recoil feels like a jolt | `recoil.kick-ticks` (8 = smooth; 3 = the old kick), `recoil.recovery` and `recovery-ticks` - the kick is an eased camera movement, rotation packets only |
| the gun is not affected by night vision / a post effect | the vanilla held item is drawn after the post effects since 26.3; a gun on the display rig (default since 0.27) is a world entity and gets them |
| blood splatters / craters glow in the dark | until 0.27 decals had a fixed brightness; now they take the light of the block they lie on. Not a texture setting: `ambientocclusion` only affects block models |
| aiming stops while shooting | fixed in 0.27: while the trigger is held the client is mining the envelope and sends no right-clicks, so the sight timed out; a live trigger stream now keeps the aim (it is released a few ticks after you stop firing) |
| the gun sways on the sights | not since 0.36 (`sway.aim-multiplier` 0): breathing and walk / run sway are gone while aiming; reload and inspect still play |
| blood looks the same everywhere | three texture sets are picked per wound by weight (`blood.styles`: default, fresh, dried) and every generated stage texture is written to `models/blood/<style>/` to edit (`blood.export-templates`); `models/blood/README.txt` |
| "update did nothing" | an older Firearms jar is still in `plugins/`; delete it and restart |
| every model purple | one bad item file rejects the whole items definition; run `/firearms check` and fix the warnings |
| a frame is purple while firing | the pack players hold is older than the server's animation index; run `/firearms pack` and let it re-send |
| the server pauses after `/firearms pack` | RP Engine rebuilding its pack on the main thread; see RPENGINE.md (batched reload) |
| a part floats or is twisted | run `/firearms pack`, read the self-check and range warnings, send the named part and the file |
| guns are purple-and-black cubes after a rebuild, or the pack only updates after a rejoin | until 0.23 the pack was handed to RP Engine, which reads every one of its 100 000+ files on the main thread at each reload and start: a minute of frozen server, a watchdog restart, a half-delivered pack. Since 0.23 the zip is served by Firearms itself on the Minecraft port (`pack.host.mode: auto` = same-port) as a second pack; RP Engine keeps only the emote rigs |
| adding one more gun turns every gun purple-and-black on clients | client memory: the client bakes every frame of every gun, roughly cubes x faces x frames x 200 bytes (ANIMATIONS.md, *Client memory*); the pack report's `client memory:` line and the CLIENT MEMORY warning say how far over it is; trim with `skip-animations`, `hide-groups`, `anim.fps` |
| adding one model turns every gun into a plain crossbow | one bad case drops the whole items file on the client; since 0.22 a model that fails to convert is rolled back to a placeholder and every case is validated before it is written - read the warning, which names the model and the cause, and send that .bbmodel |
| a Blockbench 5 model is scrambled, its animations swing wildly | plugin older than 0.21 ignored the `groups` list of Blockbench 5 files (every pivot became 0,0,0); update and rebuild |
| the pack is hundreds of MB or the build takes minutes | `anim.fps.inspect: 10` (default), per gun `skip-animations` / `hide-groups`, `anim.max-frames`; see ANIMATIONS.md *Pack size and frames* |
| three magazines or two stocks show at once | an attachment pack: `hide-groups:` per gun in guns.yml |
| players do not get the pack | `/firearms host` shows the delivery mode and the last problem |

# Viewmodel: why a held item cannot be moved per player, and how Firearms does it

## 0.38: the watchdog (no gun left behind) and no crouch movement

The 26.3 client repositions a passenger only while it is in the client's ticking-entity list (`ClientLevel.tickPassenger`:
`passenger instanceof Player || tickingEntities.contains(passenger)`). A rig part whose chunk section stopped ticking - after
a teleport, a respawn, a world change, a chunk the client dropped and read again - is never moved again and hangs in the
air where the player was. The rig is now re-mounted every `display.rig.remount-ticks` (two riding packets), re-spawned under
its own ids every `display.rig.respawn-seconds` while idle, and at once after teleport / respawn / world change / mount.
`/firearms rig` is unchanged; `display.rig.debug` logs every re-spawn.

Crouching applies no transform at all any more (the cant layer is gone). The camera-glide mirror starts `ping/50` steps
into the client's glide (`display.rig.glide-ping-compensation`), since the client changes its own pose before the server
hears of it; what remains is one round trip of the client's own passenger-point jump, which no server can remove.

## 0.37: only marked vertices are the rig; the crouch glide; the gun leads the turn

**Strict marker.** The 0.36 shader treated every opaque vertex within two blocks of the camera as the rig, because the
skin hands cannot carry the alpha marker (their per-pixel `custom_model_data` tints are forced opaque by the client).
That rule also caught blood decals, ground items and blocks next to the camera: un-bobbed, they swayed against the world
while walking, and depth-compressed, they showed through walls and players. Now the hands carry a **colour marker**: the
plugin writes every skin colour with its low three bits per channel set to R 101 / G 010 / B 101 (`CoreShaders.markHandColor`,
at most 7/255 off the skin colour), and the shader (`firearms_hand_marked`) reads the pattern back from the vertex
colour, still only within two blocks. Nothing without a marker is touched: the else-branch is the vanilla projection line.
A tinted vanilla item held within two blocks of the camera has a 1 in 512 chance of matching; white vertices never do.

**Crouch glide.** `Camera.tick` in the 26.3 client: `eyeHeight += (entity.getEyeHeight() - eyeHeight) * 0.5` - the
camera slides to a new eye height over about nine ticks, while the passenger point (and so the spacer's rig origin)
follows the pose at once. 0.34's spacer fixed the steady state but not those ticks: pressing Shift made the gun turn
about a point 0.35 blocks below the camera for half a second (and dip), standing up the reverse. `DisplayRig` now mirrors
the glide (`camEye`, the same formula, from the moment the server sees the pose change) and shifts every part by the
remaining difference in the camera frame (`upInCamera`), blended over the tick. A ping's worth of lag remains - the
client changes pose before the server hears of it - which is the limit of what a server can do here.

**Camera lead.** `ComposableWeaponAnimator.tickCamera`: the yaw / pitch deltas the server sees (recoil it sent itself
subtracted as a debt that the camera pays back a round trip later) are smoothed to an angular velocity; the lead is
`tanh(omega * sensitivity) * max` per axis at the hip, horizontal-only with a 1.5 degree tracking baseline and a 5 degree
flick cap on the sights, blended by the eased aim progress, rising over 2 ticks and settling over 5. It is its own
quaternion in the fixed layer product stance x cant x lead x locomotion. The signs (a right turn = the muzzle toward +X
in view space, a downward turn = toward -Y) follow the view-space convention measured in 0.30 and are NOT yet verified
on a client: `sway.camera-lead.yaw-sign` / `pitch-sign` flip them.

**Locators on screen.** `DisplayRig.locator` carries a .bbmodel locator through exactly the chain the parts are sent
with - the owning part's matrix of the pose on screen, the hand chain at this tick's aim progress with the player's
/viewmodel offset, the animator's layers about the hand point, the rig scale - and `WeaponBallisticsOriginSolver` turns
the view-space result into the world along the camera (plus the glide). That is where shots, tracers, the flash light
and the brass start.

## 0.36: the gun is never behind a wall, and never bobs with the world

**Walls, without shrinking.** The 0.31-0.35 wall shrink (the rig scaled toward the eye when a block was in reach) is
gone; the rig is drawn at its real size. The pack now carries the vanilla 26.3 `core/item.vsh` with an addition for the
rig's vertices (tint alpha 254, the `dye` tint default of every rig part model): after the normal projection, only the
clip-space **z** is squeezed into the front 5 % of the depth buffer - `clip.z = mix(near, clip.z, 0.05)` with `near` the
near plane's depth in whichever convention the client's driver uses - while x, y and w stay untouched. Same picture,
same size, same perspective; no wall, door or block can be drawn over the gun, and the gun's own parts keep their depth
order. The hands (whose skin-pixel tints the client forces opaque) are caught by being nearer than 2 blocks; a gun in
another player's hands is marked 253 and never compressed. The bullet ray starts at the eye, and the visible muzzle is
pulled back in front of the first block between eye and barrel, so a barrel in a wall never shoots through it.

**No vanilla bobbing on the gun.** The 26.3 client multiplies its view bobbing into the projection matrix
(`GameRenderer.renderLevel`: `bobHurt` and `bobView` on a pose stack, multiplied into the projection), not into
`ModelViewMat` (that is the camera rotation only). The bob is a translation, a roll about Z and a pitch about X with a
known structure, so the shader rebuilds the plain perspective from the matrix it is given and projects the rig with
that: the gun is pinned to the screen while the world bobs, exactly, every frame, on the client, with no server
estimate and no ping. View Bobbing off on the client = nothing folded in = nothing to undo. A damage tilt or nausea does
not have the bob's shape and is left alone. `sway.stabilizer.mode: server` keeps the 0.35 server-side estimate for a
pack without the shader.

Both shaders in the pack (`CoreShaders.java`) were compiled with glslang the way the 26.3 client compiles them (SPIR-V,
every define set: plain, GLINT, GLINT_SPECIAL, OIT alpha-only, OIT accumulate, ALPHA_CUTOUT); `ViewmodelShaderTest`
replays the bob recovery in Java on the exact matrices the client builds and recompiles the sources when glslang is
available. One failing core shader makes a client drop every server pack (0.27 taught that), so the sources are never
edited without that check.


## 0.34: no sway when looking up and down, no dip when crouching, no gun in walls

**Sway and crouch dip.** The rig's entities ride the player, and a passenger sits at the player's passenger point,
0.18 blocks above the eyes (0.23 when sneaking). The camera-billboarded rig therefore turned about a point above the
camera, and the server sent a correction whenever the pitch or the sneak state changed. That correction always
arrived a network round trip late: in between, the gun swung up and down with the view (the "sway") and dropped when
crouching. 0.34 removes the cause instead of correcting it: the parts ride a client-side **spacer** (an interaction
entity with width 0 and a negative height that rides the player), so their origin is exactly the eye. The rig then
turns about the camera itself; nothing depends on the pitch any more and the server sends no pitch corrections at
all. The spacer's height follows the player's pose (standing, sneaking, swimming, scaled). Verified on a 26.3 client:
the gun sits at the same pixels looking level, 50° down and 45° up, and when the eye height changes (scale 1.0 to
0.7, the same mechanism as sneaking). `display.rig.spacer: false` restores the old behaviour.

**Walls (0.34-0.35; replaced in 0.36 by the depth partition above).** A uniform scale about the eye leaves the picture unchanged, so the rig shrank toward the eye when a block
was in reach. 0.34 made that invisible: the shrink is instant (no blend), the test looks `scale-margin` (0.6) blocks
beyond the gun's reach and from where a moving player will be `scale-lead-ticks` (4) plus their ping ahead, a third
ray covers the barrel below the view line, the minimum scale is 0.2 (was 0.4, at which a gun pressed against a wall
still reached into it), and the rig only grows back after the wall has been out of reach for `scale-hold-ticks` (10).
An old config with `display.rig.scale: 0.4` is changed to 0.2 once.

**Other ways to stop sway, and why they were not used:**

| Approach | Verdict |
|---|---|
| Spacer entity putting the rig origin at the eye (chosen) | Removes the cause; the client does everything every frame. Costs one extra client-side entity per player holding a gun. |
| Faster pitch corrections (`pitch-blend-ticks`, sending every tick) | Can only shorten the lag, never remove it: the client draws the new view before the server hears of it. |
| Predicting the pitch on the server | Mouse movement is not predictable; wrong guesses make it jitter instead of sway. |
| A held item instead of entities (`anim.mode: composite`) | No sway at all (vanilla draws it), but no per-player `/viewmodel`, no smooth animation blending, and the gun is affected by vanilla bobbing. Still available per gun. |
| Core shader moving the hand | One failing core shader drops every server pack on 26.3; and a shader has no per-player input. (0.36 does use a core shader - validated - but for depth and the view bob, which need no per-player input.) |
| Turning off view bobbing | Client setting; a server cannot change it. Bobbing moves vanilla items too, so it is not the cause. |

## What was actually wrong (found on a real 26.3 client, 0.30)

Three bugs stacked, so nothing could be seen before 0.30; each alone would have hidden the gun:

1. **The pack never loaded.** The generated `pack.mcmeta` declared format 46; a 26.3 client refuses such a pack
   outright ("Error reading pack metadata... require a supported_formats field") and applies nothing of it. The
   client log says so, the server cannot know. Now `min_format` is 97 (never below 65).
2. **Every rig part was spawned at world 0,0,0.** The AddEntity packet was built with the constructor that takes a
   BlockPos, and that constructor uses the BlockPos as the position (it is for paintings). Now the explicit one.
3. **The display frame was mirrored.** A CENTER-billboarded display's local axes are plain view space (+X right,
   +Y up, +Z toward the camera); the rig assumed +Z forward / +X left, so the gun was placed behind the head.
   Measured with a test entity: offset (0.6, -0.2, -1.0) shows up right, slightly low, one block ahead.

Verified with screenshots on a real client (0.30 defaults, the TaCZ M4 rifle model):

| hip | aiming (`/firearms aim`) | `/viewmodel 3 1 0` |
| --- | --- | --- |
| ![hip](img/rig-hip.png) | ![aim](img/rig-aim.png) | ![viewmodel](img/rig-vm.png) |

Also seen working: the fire clip with the muzzle flash, the blend H to A and back, and (0.31) the gun against a
stone wall half a block away without reaching into it, thanks to `display.rig.scale`:

![wall](img/rig-wall.png)

## The short version

A Minecraft **item in the hand** is placed by the item model's `display.firstperson_righthand` transform, which
lives in the resource pack. The pack is the same file for every player and the server has no packet that says
"draw this player's held item somewhere else". So with conventional items a viewmodel offset can only be changed
for everybody at once, by rebuilding the pack (`/firearms pose`). Per player it is impossible with items.

The theory in the report is right: it has to be **entities**. Since 0.25 (default since 0.27) the first-person
gun is a rig of `item_display` entities that exist only in packets sent to that one player: one entity per
animated part, riding the player (passenger packet) so it follows the camera position every frame, billboarded
`CENTER` so it follows the camera rotation, and given a transformation the server computes from the gun's
first-person pose plus that player's `/viewmodel` offset. The entity's transformation is per entity, and the
entities are per player, so the offset is per player. Core shaders could also do it in principle, but a shader
has no per-player input (the pack is shared), so it would need a signal baked into item data; 0.27 tried that
route for recoil, it broke pack loading, and it is gone.

## Aiming uses the same entities

The rig also does the aim: your hip pose H (with your offset) blends to a fixed aim pose A shared by everyone and
back, interpolated by the client (`display.rig.aim-ticks`). A is tuned live with `/firearms pose <gun> aim ...`;
see FIREARMS.md *Aiming on the rig*.

## What each `/firearms rig` line means

1. **server can build rigs** - the plugin found the server's `item_display` classes (26.3 moved them to
   `EntityTypes`; 0.25/0.26 failed here silently, fixed in 0.27). NO = nothing below can work; send the message.
2. **poses loaded** - `/firearms pack` writes `models/poses.bin` with every part's pose per tick of every clip.
   Empty = the pack was never built on this plugin version, or the guns were built in frame mode.
3. **the held gun's mode** - `anim.mode: display` (config, default since 0.27) or per gun `anim: { mode: display }`.
   A frame-mode gun has its first person baked into the pack and `/viewmodel` cannot touch it.
4. **rig showing for you** - the entities were sent to your client. If this says YES and you see no gun, the
   client did not apply the pack (the part items render as nothing because their models are missing), or the
   rig sits out of view (try `/viewmodel 0 0 0` and look around; a placement bug is a `display.rig.*` tuning job).
5. **pack** - the delivery status and the URL your client was told to download; "declined"/"failed" there is the
   whole explanation. 0.27's pack carried a core shader that 26.3 clients rejected, which made the entire pack
   fail to apply: no guns, no rig, no flash. 0.28 has no shaders at all.
6. **your offset** - what `/viewmodel` stored for you.

## Testing from the console (no client input needed)

- `/viewmodel <player> <right> <up> <forward> | reset | show` (admins / console) sets another player's offset.
- `/firearms aim <player> on|off` holds or releases the sight for a player; `/firearms fire <player>` fires one shot.
- `display.rig.debug: true` logs the first parts' transforms every time a rig is (re)sent; `static-test: true`
  parks the parts two blocks ahead without riding, to tell "entities do not appear" from "placed wrong".

## Checklist when "viewmodel does nothing"

- Only one Firearms jar in `plugins/`, console shows `Enabling Firearms v0.30.0` or newer, and `/firearms pack` was run on it (older packs are rejected by the client).
- `/firearms rig` lines 1-4 green with a gun in hand.
- The client accepted the pack: the chat shows the server's pack prompt, and `/firearms host` shows no failure
  for you. A client with the pack declined shows a plain crossbow in third person and nothing in first person.
- `/viewmodel 5 0 0` then `/viewmodel -5 0 0`: the rig moves a third of a block right and left at once, no rejoin.
- Still nothing: send the six lines of `/firearms rig` and a screenshot with the pack prompt visible.

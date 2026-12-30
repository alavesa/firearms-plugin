# Firearms

Ray-based guns plugin for Paper 26.3 (compiled against the 26.3 Paper API since 0.38; the first-person rig, viewmodel and aiming verified on a real 26.3 client in 0.30).

- LEFT-click fires; **hold** left on an AUTO gun to spray (0.36: barrier-free trigger - the client's mining stream on a zero-collision client-side envelope, read by a press / sustain / release state machine), SEMI = one per click
- **0.46 hands**: `/viewmodel hands flip on|off|default` (each hand wears the other arm's skin, mirrored; also `hands.flip` / per gun `anim: hands-flip`), `hands.ignore-animations` / per gun `anim: hands-ignore` (the hands keep the holding pose and stay attached to the gun during those clips, they never disappear), and hands are drawn in first person only - dropped guns, item frames, inventory and third person show none (`hands.hide-outside-first-person`). See docs/HANDS.md section 6
- **F** reloads: magazine swap, or one round at a time for pump-action guns (shooting interrupts and keeps what was loaded)
- Ammo count shown on the item's durability bar
- Weapon weight (walk-speed penalty), accuracy (hip / aim / moving / sprint / air), packet-driven smooth recoil
- Bullets are **rays**: instant hitscan to `hitscan-range`, then a slowing, dropping projectile out to `range`; damage falls off in between
- Pass-through blocks (wood, wool, iron bars, water, lava, powder snow) when only ONE layer thick
- Magazines + ammo types: guns share magazine types, right-click a magazine to fill it from loose rounds
- Craters (bullet holes) as ItemDisplays you texture
- `.bbmodel` → resource pack: drop Blockbench files in `plugins/Firearms/models/`, run `/firearms pack`; first person is a client-side item_display rig (display mode, default since 0.27), so post effects reach the gun and `/viewmodel` moves it per player
- Aiming on the rig: each player's hip pose blends to one shared aim pose and back, interpolated by the client, tuned live with `/firearms pose <gun> aim ...`; animated blood/hole textures via .mcmeta
- 0.45: exact rotations and a permanent `static` holding pose under walking / running / crouching / aiming; one file per gun (`plugins/Firearms/guns/<id>.yml`), `/fa gun create | scan | validate`, `/fa doctor`; one broken gun, model or yml no longer affects anything else. See [ADDING_NEW_GUNS.md](ADDING_NEW_GUNS.md) and [docs/AUDIT-0.45.md](docs/AUDIT-0.45.md)
- 0.44: blood is a live pixel canvas - one `TextDisplay` per puddle drawn with a generated bitmap font (1 pixel = 1/16 block, five density shades, directional exit spray + specks, per-pixel clipping to slabs / stairs / snow, merging up to 10 x 10 blocks with disjoint overflow, erased when its block is broken, gradual rim evaporation, `/fa blood debuggrid|clear|splash`; a shot player keeps dripping for `blood.bleed-ticks`; old `unconscious` / `blood.procedural` config keys are dropped once on first start). The unconscious state, JoltRagdolls support and every older blood system are removed.
- 0.42: shields keep the walk / run sway but take no sprint carry or crouch cant; `/fa anim offset|rotate|info|reset <weapon|default> <IDLE|CROUCH|RUN|ADS|INSPECT_OFFSET>` edits every stance live; blood is one display entity per puddle / wall streak (directional growth stages, drooping wall streaks that pool on the floor, 5 min lifetime, entity cap + pooling); Shadertoy shaders in `plugins/Firearms/shaders/` become per-weapon ADS / flashlight screen effects; the muzzle flash exists only in its 2-tick window and hangs on the live barrel.
- 0.41: rig parts no longer spin during animations (the transformation is split into rotation / scale by the plugin, not the server's SVD), hidden parts no longer fly across the screen (flash cube, reload cartridge), oversized models no longer land off the hand (fit shift folded into the display); shields are rig models with equip / equip_gun animations, equip speed, pairing by gun + attachment weight, wider cover held alone
- 0.38: shields (off-hand, right-click raise, hold Q to lean out and fire, F reloads behind it; the first-person shield is a rig part that hides the gun behind it), flashlights (`kind: flashlight`: smoothed client-side light beam, beam / lens parts, post effect), attachments in four slots snapped locator-to-locator on the live rig with a dialog menu, custom 3D helmets, SCP:CB vests (no health bonus: torso shots stopped by class and the item's durability bar, arms / legs bare), indoor reverb variants (ffmpeg-rendered or your own `_reverb.ogg`), walk / run / idle loop clips, the rig watchdog (the gun never stays behind after a teleport / respawn), no crouch movement at all
- 0.37: strict viewmodel marker (blood puddles and ground items no longer sway or show through walls; the hands carry a colour marker), the crouch glide (no pitch sway / dip while crouching), camera-lead sway (the gun leads the turn, horizontal-only on the sights, flick penalty on the spread), `.bbmodel` locators `barrel` / `shell_eject` carried through the live rig as the firing and ejection origins, brass compiled out of the weapon model, full-bright randomly rolled muzzle flash, blood tiles fitted to their collision footprint, no bullet holes on water
- 0.36: the rig at its real size, never behind a wall (core item shader: depth partition, glslang-validated) and never bobbing with the world (the client's view bob is removed from the rig in the shader); dead still on the sights; `/viewmodel bobbing off` for clients with View Bobbing off; blood in three texture sets (default, fresh, dried) exported to `models/blood/<style>/` to edit
- 0.35: composable sway (counter view-bob, idle / walk / run figure-8, crouch side-cant, sprint carry, eased per-gun aim transition, inspect + aim at once), connected blood puddle tiles on any block face (slabs, snow, walls, ceilings), hands auto-remapped onto the holder's skin
- Smooth eased camera recoil (rotation packets only), camera shake; flashbang as per-player post effects (0.35: white-out, blur, drained colour that fade level by level - a post shader, never a core shader) plus a full-screen font glyph for the hard white
- Grenades: frag, incendiary, smoke, flashbang; an `experimental` gun where new features (rhythm fire detection, camera shake) are tried first; `/firearms rig` + docs/VIEWMODEL.md for viewmodel troubleshooting

Commands: `/firearms list | give <id> [n] [player] | gun create|scan|validate | doctor | attachments | shieldpose ... | models | pack | mode | reload`, `/viewmodel <right> <up> <forward> | reset`

## RP Engine

Since 0.18 models are built and delivered through RP Engine; see [docs/RPENGINE.md](docs/RPENGINE.md) for how it works and how to set it up.

## Documentation

[docs/FIREARMS.md](docs/FIREARMS.md) is the full guide (install, controls, commands, guns.yml, models, troubleshooting); [docs/ANIMATIONS.md](docs/ANIMATIONS.md), [docs/HANDS.md](docs/HANDS.md) and [docs/RPENGINE.md](docs/RPENGINE.md) go deeper.

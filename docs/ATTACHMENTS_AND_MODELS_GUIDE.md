# Attachments and models guide (Firearms 0.40)

For server admins and Blockbench artists. Everything here is read from `plugins/Firearms/`: `guns.yml`, `attachments.yml`,
`mags.yml`, and the `.bbmodel` files in `models/` (`models/attachments/` for attachments). Run `/firearms pack` after changing models.

## 1. The six slots

| Slot (yml name) | Weapon locator | Typical parts |
|---|---|---|
| `BARREL` | `locator_barrel` | suppressor, compensator, brake |
| `GRIP` | `locator_grip` | foregrips |
| `SIGHT` | `locator_sight` | red dot, holo, scope |
| `STOCK` | `locator_stock` | stocks |
| `SIDE` | `locator_side` | rail flashlight, laser |
| `AMMO_CONVERSION` | `locator_magazine` | caliber kit (.45 ACP, 5.7x28mm), its magazine / receiver |

A gun takes a part only if (a) the slot is enabled for that gun and (b) the gun is in the part's `fits` list. The menu hides/locks
the slot, and the backend refuses it too (`Registry.setMounted`). A part left in a slot the weapon no longer supports does nothing.

## 2. The weapon `.bbmodel` (barebones receiver)

The weapon model is the **stripped receiver / chassis**. Everything a player can replace is *not* in it: it is a default
attachment (section 4). What the weapon model must contain:

* **Mount locators** (Blockbench *Locator* element, or an empty bone, put inside the bone that moves with that part so the
  attachment follows reload / recoil animations): `locator_barrel`, `locator_grip`, `locator_sight`, `locator_stock`,
  `locator_side`, `locator_magazine`. Only the ones the gun uses. Also accepted: `mount_x`, `rail_x`, `attach_x`, `x_mount`.
* **`barrel`** (also `muzzle`, `muzzle_pos`): where shots, tracer and flash start. A BARREL attachment that has its own `barrel`
  locator moves the origin to its tip.
* **`shell_eject`**: where casings leave.
* Optional `flash` / `muzzle_flash` group or cube: the model's own muzzle flash (hidden while a suppressor is mounted).

The locator's **-Z** axis is "forward". A locator is a point plus an orientation; the attachment is turned to match it.

## 3. An attachment `.bbmodel` (`models/attachments/<name>.bbmodel`)

* `locator_attach` (also `attach`, `snap_point`, `mount`): the attachment's own connection point. At runtime
  `T_att = T_bone(t) · T(mount) · T(snap)⁻¹`: the snap frame is laid exactly on the weapon's mount frame, every tick.
  Model the attachment so its snap point sits where it touches the rail, with -Z pointing the way the gun's -Z points.
* BARREL parts: a `barrel` locator at the tip.
* SIDE flashlights: **`beam_origin`** at the lens (-Z = beam direction). The light is cast from there, through the live rig, so it
  stays locked to the rail through sway, recoil and reload.
* AMMO_CONVERSION kits: the model (magazine / receiver) is optional; if present it snaps onto `locator_magazine`.

## 4. Default (stock) attachments

Make every replaceable factory part its own attachment model + entry with `default: true`, and name it in the gun:

```yaml
# attachments.yml
attachments:
  default_ar_barrel:   { name: "&7Standard Barrel",  model: attachments/default_ar_barrel,  slot: barrel,  fits: [rifle], default: true }
  default_ar_sights:   { name: "&7Iron Sights",      model: attachments/default_ar_sights,  slot: sight,   fits: [rifle], default: true }
  default_ar_stock:    { name: "&7Fixed Stock",      model: attachments/default_ar_stock,   slot: stock,   fits: [rifle], default: true }
  default_ar_handguard:{ name: "&7Handguard",        model: attachments/default_ar_handguard, slot: grip,  fits: [rifle], default: true }
```

```yaml
# guns.yml
guns:
  rifle:
    default-attachments: { barrel: default_ar_barrel, sight: default_ar_sights, stock: default_ar_stock, grip: default_ar_handguard }
    revert-to-default-on-remove: true     # taking a part off puts the stock part back (false = bare rail)
```

* A **fresh gun** (and, once, a gun that existed before 0.40) gets its default parts in its PDC (`att_<slot>`).
* Stock parts are **never consumed and never handed out**: swapping red dot ↔ iron sights is free; the red dot goes back to the
  inventory, the iron sights are the gun's own.
* Because the iron sights are their own model on `locator_sight`, a Red Dot *replaces* them (one model per slot): no duplicate
  geometry from the base gun, as long as the weapon model really is barebones.
* **Existing all-in-one models (TaCZ exports):** until you split them, hide the baked-in part with `hide-groups` in guns.yml
  (`/firearms pack` lists the groups in `pack-report.txt`). Without that, the old part stays drawn under the replacement.

## 5. `guns.yml` per weapon

```yaml
  pistol:
    allowed-slots: [BARREL, SIGHT, SIDE, AMMO_CONVERSION]   # GRIP and STOCK locked on a pistol
    # blocked-slots: [stock]                                # alternative: switch single slots off (wins over allowed-slots)
    sound-radius: 19.2                                      # blocks the shot is heard at (default config sound.radius)
    sound_suppressed: firearms:pistol.fire_suppressed       # this gun's own suppressed report
```

No `allowed-slots` = BARREL, GRIP, SIGHT, STOCK, SIDE on; AMMO_CONVERSION only when listed.

## 6. Suppressed fire

```yaml
  suppressor:
    slot: barrel
    fits: ["*"]
    stats:
      volume: -0.65                # loudness
      radius: 25                   # heard at most 25 blocks away, whatever the gun's base radius (e.g. 100)
      flash: false                 # no muzzle-flash light AND the model's flash parts stay hidden
      sound-suffix: _suppressed    # plays <shot sound>_suppressed when the pack has it ...
      sound: firearms:attachments.suppressor_fire   # ... or exactly this sound
```

Sound resolution order: attachment `stats.sound` → guns.yml `sound_suppressed` → `<shot sound>_suppressed`. Put the `.ogg` in
`models/sounds/` (dotted names such as `pistol.fire_suppressed.ogg` become `firearms:pistol.fire_suppressed`); `/firearms pack`
writes them into `sounds.json`. Audible range of a sound = 16 blocks × volume, so the plugin derives the volume from the radius.

## 7. Rail flashlight (SIDE)

```yaml
  rail_flashlight:
    slot: side
    fits: ["*"]
    model: attachments/rail_flashlight        # locator_attach + beam_origin
    light: { level: 15, range: 24, smoothing-ticks: 2, post-effect: true }   # same keys as config.yml flashlight:
```

Mount it in `/fa attachments`. **Sneak + F** (or `/fa light`) switches it. (F alone stays reload / inspect.) The old standalone
`kind: flashlight` guns still work; the rail light is the preferred way.

## 8. Caliber kits (AMMO_CONVERSION)

```yaml
# mags.yml
ammo:
  round_45acp: { name: "&7.45 ACP Round",   model: round_45acp, stack: 64, ap: 1.5 }
  round_57x28: { name: "&75.7x28mm Round",  model: round_57x28, stack: 64, ap: 4 }    # ap = armour penetration vs vests / helmets
mags:
  mag_45acp: { name: "&f.45 ACP Magazine",  ammo: round_45acp, capacity: 12, model: mag_45acp }
  mag_57x28: { name: "&f5.7x28mm Magazine", ammo: round_57x28, capacity: 30, model: mag_57x28 }
```

```yaml
# attachments.yml
  conv_45acp:
    slot: ammo_conversion
    fits: [pistol, smg]
    caliber: { mag: mag_45acp, damage: 0.4, velocity: -0.2, recoil: 0.35, fire-rate: -0.1, subsonic: true }
  conv_57x28:
    slot: ammo_conversion
    fits: [pistol, smg]
    caliber: { mag: mag_57x28, damage: -0.1, velocity: 0.6, recoil: -0.1, spread: -0.1 }
```

Deltas are multipliers (`0.4` = +40 %, `-0.2` = -20 %). With the kit on: reloading needs the kit's `mag` (a pump gun: `ammo: <id>`),
shots use that round's `ap`, capacity is the kit magazine's. **Mounting or removing a kit unloads the gun**: the magazine comes back
to the inventory with its rounds (pump gun: loose rounds) and the gun starts empty in the new caliber. `subsonic: true` makes a
suppressed shot 30 % quieter again. 9mm stays the gun's own caliber (no kit = `mag:` of the gun).

## 9. Checklist

1. Weapon model: locators only for slots you want drawn; `barrel`, `shell_eject`; no replaceable parts baked in.
2. Each part: `models/attachments/x.bbmodel` with `locator_attach` (+ `barrel` / `beam_origin` where relevant).
3. `attachments.yml` entries, `guns.yml` `allowed-slots` / `default-attachments`, `mags.yml` calibers.
4. `/firearms reload`, `/firearms pack`, `/firearms give <attachment>`, hold the gun, `/fa attachments`.
5. `/firearms rig` lists the mounted parts and whether a locator was found ("not drawn on this gun" in the menu = no locator).

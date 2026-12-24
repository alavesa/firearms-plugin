# 0.45 feature health matrix

Status is what 0.44 did, before the fix. **WORKING** rows were read through and needed no change, unless the last column says otherwise.
How each result was checked is at the end.

## 1. Lifecycle, performance, stability

| Feature | Before | Root cause | Fix |
| --- | --- | --- | --- |
| Adding / removing a gun | BROKEN | One exception while reading a gun stopped the load, a YAML mistake was treated as an empty file, and data of removed guns stayed in the pack index | Every gun loads on its own; a broken file is reported with its line and skipped; removed guns are pruned from the index |
| Item of a deleted gun | BROKEN | It is a charged crossbow, so it fell back to vanilla and shot arrows; its rig stayed on screen | The item does nothing and says so once; the rig is removed |
| Tick tasks | BROKEN | One player's exception ended the tick for everybody | Each task and each player is guarded; `/fa doctor` lists tasks and failures |
| Shutdown | BROKEN | A failing step skipped the ones after it | Steps are independent |
| Host, hidden-cube and memory settings of the pack | UNWIRED | In `config.yml` they had slipped under `locators:`, while the code reads `pack.*`, so the defaults were always used | Moved to `pack:`; existing configs are migrated once |
| `/fa anim` with a typo in `guns.yml` | BROKEN | The broken file was read as empty and written back, losing every gun | Files are read strictly; a broken one is never written |
| Player data after quitting | BROKEN | Slow-down stamps, last positions and rig failures were kept | Cleared on quit |
| Grenade fire clean-up | BROKEN | It loaded chunks on the main thread | Only loaded chunks are touched |

## 2. Resource pack and delivery

| Feature | Before | Root cause | Fix |
| --- | --- | --- | --- |
| Building the pack | BROKEN | The new zip was moved into place without being read back, so a bad build replaced a good pack | Read back and checked first; the live pack changes only when the check passes |
| Broken model in a build | WORKING | | Already rolled back and drawn as a placeholder; the message now names the reason |
| Missing references | UNWIRED | Nothing checked that referenced models and textures exist | Checked in every build and by `/fa doctor` |
| Same-port host | BROKEN | A first packet under 4 bytes was held forever | The decision is made on the bytes received so far |
| Hand-over to RPEngine | BROKEN | Ran on the main thread | Runs in the background |
| Models named with capitals or spaces | WORKING | | |

## 3. `.bbmodel` conversion and hands

| Feature | Before | Root cause | Fix |
| --- | --- | --- | --- |
| Rotated cubes | BROKEN | Only 0, 22.5 and 45° on one axis were written as they are; the baked mode, the arms and the casings rounded the rest to 22.5° | The rounding code is gone. One axis: any angle is written as is. Several axes: the cube gets its own part with the exact rotation |
| Large models | BROKEN | The whole gun was scaled to fit the 48 pixel limit | Only a part that does not fit is moved and scaled, and its transform undoes both |
| Face textures | BROKEN | A face with an unusable texture index got the first texture without a word | A face Blockbench marks as empty is left out; a wrong index is named in a warning |
| Hidden cubes, meshes | WORKING | | The warning now names the mesh instead of only counting them |
| Animation detection | BROKEN | Animators were found by UUID only, blank keyframe values failed, and nothing told which clip was used | Bone name as fallback, blank = neutral value, aliases and `animation.<model>.` handled; one `[BBModel]` summary line per model |
| Casing item | REGRESSED | Its type was overwritten by "gun", so it landed in the crossbow file | Type is kept; casing rotations are exact too |
| Player skin on `left_hand` / `right_hand` | WORKING | | |

## 4. Animations and stances

| Feature | Before | Root cause | Fix |
| --- | --- | --- | --- |
| `static` holding pose | REGRESSED | The rig had no current animation between clips, and walk / run / idle loops took its place | `activeModelAnimation` is always set; one-shots return to `static`; stances are laid on top |
| Aim transition | REGRESSED | Blended from the rest pose, without `static` | `static` stays underneath |
| `/fa anim offset` | BROKEN | Accepted NaN, and reset the player's bobbing setting | Values are checked, bobbing is kept |
| Per-gun offsets | UNWIRED | Could only be saved to `guns.yml` | Saved to the file the gun comes from |
| Shield, held Q | BROKEN | The key press was stored but never read, so the lean flickered | A hold window is used |
| Off-hand shield | BROKEN | A failed or spectating show restarted the equip clip each tick | Spectators skipped, retries spaced out |
| Swap / flicker handling, ADS sway | WORKING | | |

## 5. Shaders

| Feature | Before | Root cause | Fix |
| --- | --- | --- | --- |
| Viewmodel shader | WORKING | | It was in the pack at the right path; every build now logs it, and warns loudly if it is missing |
| Vanilla held item (neutral sway) | BROKEN | Only converted models got a first-person scale of 0; placeholder guns kept the vanilla item and its sway | Placeholders are real models now, so every weapon has it; confirmed by name in the build log |
| ADS / flashlight effects | WORKING | | |

The request named `rendertype_item_entity_translucent_cull.vsh` and `rendertype_entity_cutout.vsh`. The 26.3 client has neither:
items are drawn with `assets/minecraft/shaders/core/item.vsh`, so that is the file the pack replaces.

## 6. Trigger, third person, locators

| Feature | Before | Root cause | Fix |
| --- | --- | --- | --- |
| Hold block after a world change | BROKEN | Cells of the old world were sent into the new one | Dropped when the world changes |
| Fire mode text | BROKEN | `"semi,auto"` starts AUTO, but the item and `guns.yml` said SEMI | Texts corrected; behaviour unchanged |
| Bare slot names on locators (`grip`, `sight`) | UNWIRED | Only `locator_grip` and the like were read | Accepted on real locators, not on groups |
| Charged crossbow pose, barrel origin, brass, flash, suppressed sound | WORKING | | |

## 7. Attachments and menu

| Feature | Before | Root cause | Fix |
| --- | --- | --- | --- |
| Slots | UNWIRED | Nothing compared `allowed-slots` with the mounts in the model | `/fa gun create` opens only slots that have a locator |
| Rail light | BROKEN | Its state was lost on respawn and world change | Applied again when the rig appears |
| `/fa attachments` | WORKING | | It is a vanilla dialog. **NxGUI is not used to draw it**: NxGUI is only detected and reported |
| Caliber kits | WORKING | | |

## 8. Ballistics, armour, vehicles, blood

| Feature | Before | Root cause | Fix |
| --- | --- | --- | --- |
| Point-blank shots | BROKEN | With the barrel past the target the ray pointed backwards | Traced from the eye |
| `bypass-pvp: false` | UNWIRED | Ignored for players | World PvP is checked first |
| Vehicles | BROKEN | Any tag containing "car" matched (`scarecrow`), and hits on vehicle parts could go to the nearest mob | Whole words only; the vehicle itself is hit |
| Vest and helmet durability | BROKEN | Vanilla damage wore them too | Only bullets do |
| Grenade when quitting or switching slot | BROKEN | Could be duplicated; the hand model stuck | Throw is cancelled and the model reset |
| Bullet marks and blood in water plants | BROKEN | Kelp and seagrass did not count as water | They do |
| Blood puddles | BROKEN | Merging returned the removed puddle and left a stray display; pistons were ignored | Returns the surviving one; pistons remove puddles |
| Unconscious state, JoltRagdolls, old blood | WORKING | One leftover method and some docs | Removed |

## How this was checked

- **Build**: 125 unit tests pass. The shader compiles with glslang against the 26.3 client's own include files.
- **Client code**: all 103 models of a test pack were read with the 26.3 client's own model parser.
- **Paper 26.3 build 258**: the commands were run with two deliberately broken files present. A scripted player then equipped, crouched, ran, aimed,
  fired, reloaded, switched, tuned with `/fa anim`, opened the attachment menu, and held a gun while its file was deleted.
- **Pack delivery**: the zip downloaded from the Minecraft port has the same SHA-1 as the one on disk.
- **Rotations**: the transforms sent to that player match Blockbench's maths within 0.04° (three-axis cube, rotated group, animated hand).

Not checked: the picture on a real client. View bob, wall clipping and post effects need a look in game. SBV and RPEngine were not installed
on the test server. The remaining rows come from reading the code.

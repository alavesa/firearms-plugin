# Adding a new gun

Four steps, no restart, no YAML written by hand. (`/fa` = `/firearms`; you need `firearms.admin`.)

## 1. Drop the model in

Save the Blockbench project as `plugins/Firearms/models/guns/my_rifle.bbmodel`. No dot in the name besides `.bbmodel`.

What the plugin looks for in it (everything is optional, a missing item is reported):

| In Blockbench | Names | Used for |
| --- | --- | --- |
| Animations | `static`, `fire`, `reload`, `inspect`, `equip` | `static` is the pose the gun is held in; the others play once and return to it |
| Locators | `barrel`, `shell_eject` | where shots and casings leave |
| Locators | `locator_barrel`, `locator_grip`, `locator_sight`, `locator_stock`, `locator_side`, `locator_magazine` | attachment slots; only the ones that exist are opened |
| Groups | `left_hand`, `right_hand` | drawn with the player's own skin |
| Group or cube | `muzzle_flash` | shown only while firing |

Use cubes. Any rotation is kept exactly. A freeform *mesh* becomes its bounding box and is named in a warning.

## 2. Create the gun

```
/fa gun create my_rifle my_rifle.bbmodel
```

This reads the model, writes the commented file `plugins/Firearms/guns/my_rifle.yml`, builds the pack and sends it to everyone. When
chat says *Ready*, take the gun and its magazine:

```
/fa give my_rifle
```

Don't remember the file name? `/fa gun scan` lists every model without a gun, with the command to click.

## 3. Validate and tune

```
/fa gun validate my_rifle
```

Each line is PASS, WARN or FAIL, and says what to do. After changing the **model**, `anim-names` or `hide-groups`, run `/fa pack`. After
changing **numbers or sounds** in the yml, run `/fa reload`.

Move the gun on screen while you hold it (blocks: right, up, back; degrees: pitch, yaw, roll; `~0.02` adds to the current value):

```
/fa anim offset my_rifle IDLE 0.02 -0.05 0
/fa anim rotate my_rifle ADS 0 1.5 0
```

States: `IDLE`, `CROUCH`, `RUN`, `ADS`, `INSPECT_OFFSET`. The change is live and saved to the gun's own file.

## 4. Check everything

```
/fa doctor
```

Chat shows what needs attention; the console gets the whole report.

## If something goes wrong

- **A mistake in one gun never affects the others.** That gun is skipped, or drawn as a placeholder, and the console says why.
- **A failed pack build changes nothing.** The new zip replaces the old one only after it has been read back and checked.
- **To remove a gun**, delete `guns/my_rifle.yml` (and its model) and run `/fa pack`. Copies players still carry do nothing.
- Guns in `guns.yml` work as before. A gun defined in both places is read from its own file.

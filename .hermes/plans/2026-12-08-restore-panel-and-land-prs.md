# Restore the full Forsigh panel and land the Raitofod PRs (0.30.75 line)

Owner: Forsigh · autonomous run · 2026-12-08

## What is actually wrong (measured, not guessed)

1. **Sections are feature-gated.** `ForsighSettingsActivity` builds a section only when the build
   carries the matching patch row: Audio needs `audio_apps`, Alerts needs `alert_distances` /
   `radars`, Customization needs `map_theme` or `ui-themes`, Driving needs `resume_drive_prompt`.
   A build patched with the **10 defaults** has none of those extras, so the panel renders
   "MORE PATCHES" and the catalogue rows and the sections look gone. They were never removed -
   the default selection does not light them up.
2. **The entry row is fragile.** `SettingsBar` inserts into Waze's settings list; on 5.29 the list
   is not the plain `LinearLayout` the first attempt assumed, and the row has been landing in the
   drawer's list instead of Settings. dev.6 adds a frame-pin fallback, but placement is not yet
   proven on a clean install.
3. **The three Raitofod branches are not in `dev`.** `pr30`, `pr38`, `pr39` all exist locally and
   none is an ancestor of `dev` (`git merge-base --is-ancestor` says NO for each).

## Phases

### Phase A - truth table (no code)
- Map every panel section to the patch row(s) that create its feature flag.
- Record which of those rows are `default: true` in `patches-list.json`.
- Output: a table in the record file, so the next session does not re-derive it.

### Phase B - make a normal build light up the whole panel
- Set `default: true` on the rows that own a panel section: Audio apps, Alert distances, Speed
  cameras (Radarbot), Day/Night map skin, Resume drive prompt; UI themes only if that row exists.
- Keep genuinely destructive or experimental rows off by default.
- Gate: patching with defaults only must produce every section (Audio / Alerts / Customization /
  Driving / More / About), checked from a `uiautomator` dump on the emulator.

### Phase C - restart prompt and bottom bar
- Confirm the pending-restart store (`ForsighSettings`) and the bottom bar in
  `ForsighSettingsActivity` are wired, and that a change that needs a restart raises the
  "Changes made - restart now?" prompt.
- Gate: toggle a restart-needing row on the emulator, dump the UI, and see both the prompt and the
  bar; then restart and confirm the value applied.

### Phase D - land the PRs, in this order
1. `pr30` - Any audio app row (AudioApps.java, Texts.java, CustomAudioAppPatch).
2. `pr38` - Alert distances sheet on 5.29 (ModSettingsPatch, ConfigOverridesPatch, Overrides).
3. `pr39` - Radarbot camera work (CarCard, Radars, RadarbotConnectPatch) - **last**, because Raitofod
   is still pushing to it; merge it only after the first two are green.
- Conflicts expected in `settings.gradle.kts`, `extensions/proguard-rules.pro`, `patches-list.json`,
  and the alert-distances module. Resolution rule: keep the newer panel-era code, add the PR's new
  files wholesale, never drop a row.
- Gate after each merge: `verifyVersion` + `buildAndroid` (rc=0), then the dex gate
  (`tools/verify-dex-branches.py`, expect 0 broken branch targets), then the panel dump again.

### Phase E - one build, full proof
- `0.30.75-dev.7` from `dev`, patched with **all** rows on Waze 5.29.0.0.
- Checks: 41+ rows listed, dex gate clean, all panel sections present, restart prompt fires,
  map skin picker opens, radar rows behave, entry row sits inside Settings (not the drawer).
- Deliver the `.mpp` to `Desktop\hermes\waze\patches\` with sha256. Publish only on approval.

## Risks
- The PR branches predate the in-app panel; their module layout (`settings.gradle.kts`) may conflict
  with the merged module. Resolve by taking the panel-era build files and only adding new sources.
- `pr39` may move under us; treat it as the final merge and re-fetch before merging.
- The emulator is set to `pl-PL` on purpose: any regression in language independence shows up here.

## Definition of done
A patched APK where the panel opens from Settings in Polish, every section builds, a change raises
the restart prompt, and the PR work from #30, #38 and #39 is present and listed in the bundle.

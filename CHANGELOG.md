# Changelog

## 2.3.0 — 2026-11-30

### Added
- **Pocket + Contour** (Cut Settings ▸ *Pocket + Contour*) — prepares a clearing pocket and a finishing
  contour for the selected shapes in one dialog, each with its own tool, depths, feeds, spindle speed and Safe Z.
  - Pocket: **Inside Pocket** or **Background Pocket** (clears around the shapes inside a rectangular boundary);
    nested shapes become islands with full cutter clearance, overlapping shapes are merged.
  - **Residual stock** is shown in orange where the cutter cannot reach (corners, narrow passages, stepover).
  - Contour: On Path / Inside / Outside with a **Flat End Mill** or a **V-Bit** (cut width from angle and depth).
  - Preview with toggles for original geometry, pocket, contour and residual stock.
  - Export each program separately or **Export Both** as `<project>_01_pocket.nc` and `<project>_02_contour.nc`
    (written together or not at all); both use the same G54 XY origin and material-top Z0.
- **File ▸ SVG Curve Precision** — curve sampling step for subsequent SVG imports (0.01–1 mm, default 0.1 mm).

### Performance
- Pocket calculation simplifies densely sampled curves first (within 0.002 mm, with matching extra clearance):
  a 100 mm circle at 0.1 mm sampling went from about 16 s to 0.2 s.
- Calculation and export run in the background, so the dialog opens at once and stays responsive;
  G-code text is generated only when exporting.

## 2.2.0 — 2026-11-29

### Added
- **Machine (Serial)** — control the CNC 1830 (GRBL 1.1) over a serial port, in the spirit of grblControl:
  connection and GRBL settings, live state with work/machine coordinates, console with history,
  G-code streaming (open a `.nc` file or send the current project) with progress, pause/resume and abort.
- Machine buttons: Home (returns to work X0 Y0 at Safe Z, or `$H` when limit switches are enabled),
  Zero XY / Zero Z, Safe Z, **Zero test** (slowly down to Z0 to check the bit in the collet),
  Z-probe with a confirmation, check mode, feed hold / cycle start, spindle, feed/rapid/spindle overrides.
- Manual XY moves (jog, "Move spindle here") first lift to Safe Z above the material — never lower it.
- 2D machine preview with the **platform** travel area and a warning when the toolpath leaves it;
  **Machine** view (platform slides in X, spindle on Y) and **Coordinates (Pro)** view.
- **File ▸ Open Recent** and a remembered last folder for all Open/Save dialogs.

### Changed
- G-code export rapids down only to Z+1 mm; the last millimetre and the cut use the Plunge Rate.
- All user-visible texts are in English (ready for later translation).

### Fixed / Safety
- **Abort always stops the spindle**: feed hold → soft reset → M5/M9, with a 1 s fallback reset;
  available whenever the machine is connected.
- Warning before Home when a work zero was set before homing.

## 2.1.0
- Box selection (window/crossing) with Shift/Ctrl/Alt, Space + drag panning, Undo Move (Ctrl+Z).
- Configurable Safe Z: the cutter lifts before every XY move.

## 2.0.0
- Spiral Pocket, G-code simulation and self-contained `.dcnc` projects.

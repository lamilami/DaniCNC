# Changelog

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

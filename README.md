# SimpleCAM 1830 🍒

Version **2.3.0** adds a combined Pocket + Contour operation (inside or background pocket with islands, residual-stock preview, flat or V-bit contour, paired G-code export) and adjustable SVG curve precision — see [CHANGELOG](CHANGELOG.md). Version 2.2.0 added direct machine control over a serial port (GRBL), a platform preview, Open Recent and a safer Abort. Version 2.1.0 added box selection (window/crossing) with Shift/Ctrl/Alt, Space + drag panning, Undo Move (Ctrl+Z) and a configurable Safe Z: the cutter lifts before every XY move and drops to Z0 at the start point of each cut. Version 2.0.0 added Spiral Pocket, G-code simulation and self-contained `.dcnc` projects.

[![Download installer for Windows v2.3.0](https://img.shields.io/badge/Download_Installer-v2.3.0_x64-0078D4?style=for-the-badge&logo=windows&logoColor=white)](https://github.com/lamilami/DaniCNC/releases/download/v2.3.0/SimpleCAM-1830-2.3.0-Windows-x64-Setup.exe) [![Portable ZIP v2.3.0](https://img.shields.io/badge/Portable_ZIP-v2.3.0_x64-555555?style=for-the-badge&logo=windows&logoColor=white)](https://github.com/lamilami/DaniCNC/releases/download/v2.3.0/SimpleCAM-1830-2.3.0-Windows-x64.zip)

[Release notes and SHA-256 checksums](https://github.com/lamilami/DaniCNC/releases/tag/v2.3.0)

**Simple 2D CAM for CNC hobbyists.**

From an SVG drawing to GRBL G-code, in a straightforward desktop workspace.
Open your design, choose how to cut it, check the toolpath and export.

*Made for makers, not subscriptions.*

![SimpleCAM 1830 with an SVG panel, outside toolpath, START markers and cutting settings](docs/screenshots/workspace.png)

## Start cutting your design

1. **Open SVG** — load your drawing.
2. **Select a contour** — set the tool diameter, cut depth, depth per pass, feed, plunge and spindle speed.
3. **Choose On Path, Inside, Outside or Pocket** — see the cutter-centre toolpath update immediately. Pocket uses connected offset rings (Spiral), with Step Over from 1–50% of the tool diameter (default 40%). Links that cannot fit the cutter use separate paths with a retract.
4. **Export G-code** — save the selection or the entire drawing as a GRBL `.nc` file.

Right-click a contour or toolpath to **set its start point**, **reverse its direction** or **export the selection**.
The green **START** marker shows where cutting begins. Each separate toolpath keeps its own start and direction as you adjust the cut.

## A small workspace with useful tools

- SVG import with dimensions in millimetres.
- **Save Project / Open Project** (`.dcnc`) — a self-contained XML file containing the original SVG, exact current contour positions, cutting parameters, Pocket Step Over, start points/directions and grid/preview settings. The original SVG file is not needed to reopen a project. **Ctrl+S** saves, **Ctrl+Shift+S** saves a copy, **Ctrl+O** opens a project and **Ctrl+Shift+O** imports SVG. Unsaved changes are marked with `*` and prompt before replacing or closing a project.
- Zoom, pan (middle mouse button or **Space + left drag**), grid snapping and precise X/Y placement.
- Multiple selection with **Shift/Ctrl + Click** and shared cutting settings.
- **Box selection** — drag on empty space: left→right selects contours fully inside the box (blue), right→left also selects contours the box touches (green, dashed). Hold **Shift/Ctrl** to add to the selection or **Alt** to remove from it; Shift + drag also starts a box over a contour.
- Inside/outside tool compensation powered by **Clipper2-java**.
- Open and closed contours, including compound SVG paths with holes.
- Toolpath preview and G-code export with multiple depth passes.
- **Safe Z** (toolbar, default 5 mm, saved in the project): with Z0 on the material top, the program lifts first, travels only at Safe Z, rapids down only to Z+1 mm above the start point of each cut, then continues at the Plunge Rate into the material. Closed contours plunge for the next pass in place; open paths lift and return to the start.
- **Simulate G-code** — play the generated program in a separate window, with a moving tool marker, XYZ, current G-code line, timeline, pause/reset and 1×–64× playback. G1 timing follows the programmed feed, including Z plunges; G0 uses the configurable preview speed (default 1500 mm/min). Timing assumes constant speed without acceleration and an initial work position of X0 Y0 Z0 (Z zeroed on the material top). The simulation is a snapshot of the chosen selection or project.
- **Machine (Serial)** — connect to the CNC 1830 (GRBL 1.1) over a serial port, in the spirit of grblControl/Candle: port/baud selection, live state with work and machine coordinates, Home, Unlock, Reset, Zero XY/Z, Restore origin, Safe position (machine Safe Z), Z-probe commands, check mode, feed hold/cycle start, step jogging, spindle on/off and speed, feed/rapid/spindle overrides, a console with history, and G-code streaming (open a `.nc` file or send the current project) using the character-counting protocol with progress, pause/resume and abort. Settings are remembered between sessions.
- **About SimpleCAM** in the toolbar, with credits, version and offline license notices.

Toolpath edits leave the imported SVG geometry intact. For closed paths, the start can be anywhere along a segment; for open paths, choose either end.

<details>
<summary>More screenshots — inside cuts and shared settings</summary>

**Inside cut with a custom start point**

![Inside tool compensation with a 6 mm cutter and a START point on the straight segment](docs/screenshots/inside-cut.png)

**Select several contours and edit their cutting settings together**

![Four mounting holes selected together with shared Inside cutting settings](docs/screenshots/multiple-selection.png)

Try the drawing: [maker-panel.svg](samples/maker-panel.svg).

</details>

## Windows — unzip and run

Extract the complete **Windows x64 ZIP**, open the `SimpleCAM` folder and double-click **`SimpleCAM.exe`**.

Java and JavaFX are included. No separate Java installation, Maven or installer is needed.
Keep the `app` and `runtime` folders beside the executable. Sample SVG drawings are included in `samples`.

## Current scope

SimpleCAM prepares **2D toolpaths and GRBL G-code**, including Spiral Pocket clearing. Holding tabs, Zigzag strategies, 3D machining and heightmap probing are not implemented.
Real-machine validation is still pending.

The export uses **Z0 at the material surface** and a **Z+5 mm retract**. Check the generated program, work zero and clamp clearance before running it on your CNC.

## Build it yourself

On Windows, use a **JDK 23 or newer** with `JAVA_HOME` configured:

```powershell
.\mvnw.cmd compile javafx:run
```

Run the tests:

```powershell
.\mvnw.cmd test
```

Build the portable Windows x64 ZIP with a Windows x64 JDK:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/package-windows.ps1
```

The packaging script runs the tests and writes the ZIP and SHA-256 checksum to `target/dist`.

## Credits

**Responsible Person** — [Daniel Denkov](https://github.com/lamilami)

**Software Development** — Claude · Anthropic; Codex · OpenAI

**Architecture & Technical Assistance** — ChatGPT · OpenAI

Built with **Kotlin**, **JavaFX** and **Clipper2-java**. Full third-party notices are available in the application's **About → Licenses** tab and [THIRD-PARTY-NOTICES.txt](src/main/resources/org/example/danicnc/THIRD-PARTY-NOTICES.txt).

**Special Thanks** — To the open-source community and everyone making useful tools freely available.

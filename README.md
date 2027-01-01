# SmoothMotion Blur

A lightweight, client-side temporal motion-blur mod for Minecraft **1.21.11** (Fabric), designed to work with Sodium and without Iris.

## Controls
- **B** — toggle motion blur.
- **V** — cycle Low / Medium / High strength.

The effect blends the previous world frame with the current frame. The blend weight is driven by camera rotation, so a stationary camera does not keep a ghost image on screen.

## Build
Requires JDK 21. GitHub Actions builds the mod automatically on every push to `main`.

Open **Actions → Build SmoothMotion Blur → latest run → Artifacts** and download `SmoothMotionBlur-1.21.11`. Inside the downloaded artifact ZIP is the installable mod JAR. Put that JAR in `.minecraft/mods`.

## Notes
- This is a client-side mod, not a shader pack.
- Fabric API is required.
- Sodium is recommended; Iris is not required.
- The renderer uses the OpenGL framebuffer active during Fabric's `WorldRenderEvents.END_MAIN` callback. If a third-party renderer changes that framebuffer path, the effect safely skips that frame.
- The first build is a test build. Please report any crash or visual issue with the latest.log / crash report.

# SynaTools feature integration map

This tracks the independent SynaTools implementation of capabilities reviewed in the supplied Ka0SGFX and Catsmoker source archives. It is a feature map, not a claim that every item is already implemented.

| Area | SynaTools destination | Current state |
|---|---|---|
| Installed game discovery and launch | X Gaming Hub / Game Library | Existing scanner; UI expansion pending |
| Per-game configuration and profiles | X Gaming Hub / Game Profiles | Planned integration |
| FPS, CPU, RAM, temperature and power telemetry | X Gaming Hub / Overlay | Existing overlay scaffold; telemetry expansion pending |
| Crosshair overlay | X Gaming Hub / Overlay Tools | Planned |
| Resolution, DPI and frame-rate presets | X Gaming Hub / Display Tuning | Planned; device/API capability checks required |
| Game configuration editor and presets | X Gaming Hub / Game Config | Planned; import/export and per-title validation required |
| Root and Shizuku command bridge | Privileged / Bridge | Existing foundation |
| LSPosed/Xposed integration | Optional integration module | Planned |
| GPU driver catalog, import and install/uninstall | Driver Manager / Backends | Existing foundation; backend coverage expansion pending |
| Diagnostics and system logs | Diagnostics | Existing foundation |
| Automation intents / Tasker integration | Automation API | Planned |
| Device spoofing | Not enabled by default | Requires explicit design, compatibility review and user consent |

## Implementation rules
- Reimplement capabilities in SynaTools architecture; do not copy Catsmoker source files or UI.
- Keep Root, Shizuku and LSPosed paths optional and capability-gated.
- Never report a control as active unless the operation was accepted and verified.
- Keep game-specific configuration reversible and scoped to the selected package.
- Do not claim universal GPU support until each backend and ABI is implemented and tested.

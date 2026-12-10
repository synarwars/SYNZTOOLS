# Reference source inventory

This document fixes the three repository archives as the canonical references for the SynaTools integration work.

## Canonical references

| Repository file | Verified archive root | Role in the integration |
|---|---|---|
| `SynaTools-3.0.0-source.zip` | `SynaTools/` | SynaTools baseline and source history. Use to compare intended SynaTools 3 behavior and recover project-specific implementation details. |
| `k.zip` | `Ka0SGFX-2.1.1/` | Ka0SGFX 2.1.1 reference. Contains the app/domain/UI, driver catalog and manager, privileged/bootstrap/bridge and patcher modules. |
| `c.zip` | `catsmoker-app-22-2.1.1/` | Catsmoker 22.2.1 feature reference. Archive inventory includes gaming/display/network controls, overlay-related code, profile and assignment models, spoofing integrations, and optional full-distribution components. |

Archive identities were verified from their ZIP central-directory entries on the repository's `main` branch. These are reference inputs; do not treat the archive filenames as runtime feature implementations.

## Integration rules

1. SynaTools' current Kotlin/Compose project tree remains the application baseline. Preserve its package identity, navigation, game scanning, driver catalog, patch orchestration, privileged access, diagnostics, and existing settings.
2. Use Ka0SGFX as the primary reference for SynaTools 3 app behavior, driver workflows, patch lifecycle, and Root/Shizuku integration. Port behavior into the existing `dev.synatools` architecture rather than restoring old package names or branding.
3. Use Catsmoker as a feature/behavior reference for the new **X → Catsmoker** workspace. Rebuild selected capabilities as native SynaTools screens and services; do not copy Catsmoker branding, ads, analytics, distribution gates, or unrelated app infrastructure.
4. A visible control must call a real capability and report its actual result. If Android, the device vendor, Root/Shizuku authorization, an optional framework, or a compatible backend does not expose the required operation, show it as unavailable with a reason; never simulate success.
5. Keep operations scoped to the selected app/device profile, validate inputs, make reversible changes where possible, and provide restore/default behavior. Do not apply device-wide changes as a side effect of opening a screen.
6. GPU driver activation must be gated by vendor, ABI, Android version, driver metadata, and backend compatibility. Importing or detecting an archive is not proof that it can be activated. Do not describe the current Adreno-oriented Vulkan path as universal GPU support.
7. Renderer preferences such as SkiaVK/SkiaGL may only be applied through Android-supported mechanisms that actually affect the target process. A saved preference alone is not evidence that the renderer changed.
8. Keep the requested SynaTools silver/black identity, connected SYN mark, English descriptions, creator credit, and Donate link. Remove obsolete Ka0 branding and ANGLE references from the shipped product.
9. Preserve upstream license notices and redistribution restrictions. Ka0SGFX declares AGPL-3.0. Catsmoker declares CC BY-NC-SA 4.0; its source is a feature reference only unless a separate license review authorizes direct reuse. Driver payloads retain their own vendor/author terms.

## Feature verification standard

For every integrated feature, record:
- UI entry point and owning source/service;
- required Android API level and permissions/access mode (non-root, Root, Shizuku, or optional LSPosed);
- supported vendors, ABIs, and device constraints;
- the operation performed and how its result is verified;
- failure/unavailable states and rollback/default behavior;
- build and device-test evidence.

A feature is complete only when the UI is wired to the real implementation, its capability checks are accurate, errors are surfaced, and the operation has been validated on a compatible device. A compiling placeholder or an unverified toggle is not completion.

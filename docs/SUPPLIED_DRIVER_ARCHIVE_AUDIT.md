# Supplied driver archive audit

The following uploaded archives were inspected in full at the ZIP-entry level. Inspection inventories files; it does not install or activate them.

| Archive | Entry count | Key contents / result |
|---|---:|---|
| `OGL_744.16_VK1.3_[R].zip` | 82 | Adreno vendor package: `lib64/hw/vulkan.adreno.so`, EGL/GLES libraries, OpenCL, GPU KBC binaries, firmware, permissions XML, installer scripts. Contains both 64-bit and 32-bit trees. |
| `OGL_676.63_VK_1.3_[R].zip` | 90 | Adreno vendor package: `lib64/hw/vulkan.adreno.so` and 32-bit companion libraries, EGL/GLES, OpenCL, KBC, firmware, permissions XML, installer scripts. |
| `turnip_amaral_26.3.0-devel_v4.7.3.8.zip` | 2 | `libvulkan_freedreno.so` plus `meta.json`; metadata declares Android API 29 minimum and Vulkan 1.4.363. |
| `catsmoker-app-22-2.1.1.zip` | 1,067 | Full Android source archive. Feature references include game configuration editors, display controls, performance overlay, crosshair overlay, DNS controls and automation. License: CC BY-NC-SA 4.0. |
| `Ka0SGFX-2.1.1.zip` | 182 | Android source archive with driver catalog/import, GPU detection, patch orchestration, Root and Shizuku paths. License: AGPL-3.0. |

## Activation boundary

- Adreno vendor packages are not generic app-private Vulkan ICD archives. Their vendor layout, companion libraries, permissions, firmware and install scripts are interdependent; the current per-app ICD path must not cherry-pick one library and claim the full vendor package was applied.
- Turnip is an Android/Bionic Freedreno ICD package. It still requires a compatible Adreno GPU generation and ABI validation.
- The supplied archives do not establish working Mali, PowerVR, Xclipse or other vendor activation backends. Those packages may be inventoried and diagnosed, but activation must remain blocked until a matching backend exists.
- An archive's `.so`, `.json`, XML, script, firmware and binary entries are all part of the inventory. Only a verified Vulkan ICD candidate may be passed to an activation backend.

## Source license handling

Catsmoker source is used as a feature/behavior reference, not copied wholesale. Any direct derivative requires compliance with CC BY-NC-SA 4.0, including attribution, non-commercial use and ShareAlike. Ka0SGFX-derived code must comply with AGPL-3.0. Keep their notices and source availability obligations when distributing derivative code.

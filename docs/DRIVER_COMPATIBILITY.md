# Driver package compatibility

This document records what was actually present in the supplied archives. It is an inventory, not a certification that a package is safe for every device.

## Mesa PanVK / Panfrost (Arm Mali)

| Archive | Package metadata | Android API floor | Payload |
|---|---|---:|---|
| mali-panvk-27.0.0-devel-r10.zip | PanVK Mali Bifrost/Valhall, Mesa 27.0.0-devel, package 11 | 31 | libvulkan_panfrost.so |
| Mesa-PanVK-Android-v26.3.1-795ca7ff-adrenotools.zip | Mesa PanVK 26.3.0-devel (git-795ca7ff3e), package 26.3.1 | 29 | libvulkan_panfrost.so |
| panvk_faux123_v1.1.8.adpkg.zip | Experimental PanVK; metadata names Mali-G57/G77/G610/G710 and mali_kbase | 29 | libvulkan_panfrost.so |

All three PanVK payloads inspected are ELF64 AArch64. PanVK requires a compatible Mali kernel interface and userspace integration. The faux123 package explicitly describes itself as experimental and not conformant; do not present it as a production-certified driver.

## Mesa Turnip / Freedreno (Qualcomm Adreno)

| Archive | Package metadata | Android API floor | Payload |
|---|---|---:|---|
| Turnip_Gen8_V39_Patched.zip | Turnip Gen8 V39-patched; description says A8xx Android/Bionic | 28 | libvulkan_freedreno.so |
| turnip_amaral_26.3.0-devel_v4.7.3.8.zip | Turnip Amaral 26.3.0-devel v4.7.3.8; Vulkan 1.4.363 | 29 | libvulkan_freedreno.so |

Both inspected Turnip libraries are ELF64 AArch64. The Gen8 package's metadata specifically targets A8xx; it must not be advertised as suitable for older Adreno generations without explicit package support.

## Qualcomm proprietary Adreno bundles

| Archive | Observed structure | Notes |
|---|---|---|
| OGL&VK_819.0_v2_[KSU].zip | Magisk/KSU-style module; system/vendor/lib and lib64; EGL, Vulkan, firmware and vendor dependencies | Contains 32-bit ARM and 64-bit AArch64 payloads. |
| OGL&VK_819.0_V2_[R].zip | Recovery-style archive; lib, lib64, firmware | Contains both ARM32 and ARM64 vendor libraries. |
| 819.0.2+762.40-Components.zip | Magisk module layout under system/vendor; EGL, Vulkan, OpenCL and support libraries | Contains both ARM32 and ARM64 payloads. |
| OGL_676.63_VK_1.3_[R].zip | Recovery installer; EGL/Vulkan, firmware, GPU KBC data, permissions and QTI display mapper libraries | Contains 32-bit and 64-bit libraries. Installer scripts target vendor paths. |
| OGL_744.16_VK1.3_[R].zip | Recovery installer; EGL/Vulkan, firmware, GPU KBC data and permissions | Contains 32-bit and 64-bit libraries. Installer scripts target vendor paths. |

These are vendor driver stacks, not interchangeable single-file Vulkan ICDs. Their dependencies, firmware, display mapper interfaces, ROM build and SoC generation matter. Do not extract one library and call it a complete driver. Do not install these bundles by copying their contents over a running vendor partition without a device-specific compatibility check and recovery plan.

## Validation requirements before installation

1. Parse the archive safely; reject path traversal, symlinks, malformed ZIP entries and decompression bombs.
2. Read package metadata where present, but treat it as untrusted input.
3. Inspect every ELF payload: class, machine, ABI, dynamic dependencies and expected Android linker compatibility.
4. Classify the package as Mesa ICD, vendor driver stack, or Magisk/KernelSU/recovery module. Never flatten these formats into one generic layout.
5. Match GPU vendor/family, device generation, Android API, ROM/vendor interface and kernel requirements.
6. Verify required companion libraries and firmware. An ELF header alone is insufficient.
7. Preserve the current driver state and provide a rollback path before privileged writes.
8. Verify the installed Vulkan/EGL stack after reboot using runtime diagnostics.

## Important limitations

- PanVK and Turnip are separate Mesa driver families with different GPU/kernel requirements.
- Qualcomm proprietary bundles should only be used with compatible Qualcomm device/ROM combinations.
- A valid ARM64 library is not automatically compatible with all ARM64 Android devices.
- The archives supplied do not provide a tested device matrix. Real hardware validation remains required.
- Package metadata and filenames are claims from the package author; SynaTools should independently validate binary structure and compatibility.

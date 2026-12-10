# Driver archive compatibility notes

The importer inventories every non-directory ZIP entry and records `.so` libraries and `.json` manifests. The Shizuku bootstrap preserves the archive directory tree when unpacking, then resolves the requested Vulkan ICD by `meta.json` or a Vulkan-named `.so` (preferring 64-bit layouts). It does not treat an arbitrary `.so` as a Vulkan driver.

| Supplied archive | Detected Vulkan library / layout | Android status |
|---|---|---|
| `OGL_676.63_VK_1.3_[R].zip` | `lib64/hw/vulkan.adreno.so` (with 32-bit companion tree) | Adreno 64-bit layout; vendor/device match still required |
| `OGL_744.16_VK1.3_[R].zip` | `lib64/hw/vulkan.adreno.so` | Adreno 64-bit layout; vendor/device match still required |
| `OGL&VK_819.0_V2_[R].zip` | `lib64/hw/vulkan.adreno.so` | Adreno 64-bit layout; vendor/device match still required |
| `OGL&VK_819.0_v2_[KSU].zip` | `system/vendor/lib64/hw/vulkan.adreno.so` | Adreno 64-bit layout; vendor/device match still required |
| `Turnip_Gen8_V39_Patched.zip` | `libvulkan_freedreno.so` | Android/Bionic Turnip package; supported only on compatible Adreno hardware |
| `Mesa-PanVK-v26.3.1-795ca7ff-EMULATOR.zip` | `libvulkan_panfrost.so` | **Not an Android mobile binary**: metadata declares `linux-aarch64-glibc` and `mali_kbase`; inspection/import is allowed, activation is rejected |

This is not a universal all-GPU promise. The current native hook and root carrier pipeline are 64-bit Vulkan-oriented and Adreno-centric. Mali/Panfrost, PowerVR, ARM Immortalis, and other vendors need vendor-specific HAL integration and matching kernel/userspace ABI before activation can be supported safely.


## GPU vendor boundary

The app can identify common Adreno, Mali/Immortalis, PowerVR, Xclipse, NVIDIA, Intel, and software-renderer labels for diagnostics. This does not make the driver archives universal. The current custom ICD injection path remains ARM64 and Adreno-oriented; non-Adreno archives must not be treated as compatible without a matching vendor-specific backend and device validation.

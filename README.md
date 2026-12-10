# SynaTools

<p align="center">
  <strong>Android graphics toolkit · GPU driver lab · per-app graphics profiles</strong><br/>
  A practical workspace for inspecting Android graphics stacks and managing compatible driver packages.
</p>

<p align="center">
  <a href="https://github.com/synarwars/SYNZTOOLS/actions/workflows/android.yml"><img alt="Android CI" src="https://github.com/synarwars/SYNZTOOLS/actions/workflows/android.yml/badge.svg"></a>
  <img alt="Platform" src="https://img.shields.io/badge/platform-Android-3DDC84?logo=android&logoColor=white">
  <img alt="GPU packages" src="https://img.shields.io/badge/driver%20families-Adreno%20%7C%20Mali-6C63FF">
  <img alt="License" src="https://img.shields.io/badge/license-see%20LICENSE-blue">
</p>

SynaTools is an Android graphics utility focused on **driver awareness, controlled driver deployment, and application-level graphics configuration**. It is designed to make the state of a device's graphics stack understandable before making changes.

> **Compatibility comes before forcing.** A driver is only offered for a device when its vendor, GPU family, Android ABI, Android version, package layout, and required system interfaces are compatible.

## What is in this repository?

| Area | Purpose |
|---|---|
| Device diagnostics | Identify the GPU, renderer, Vulkan/EGL capabilities, ABI and Android environment. |
| Driver catalog | Inspect driver package metadata and distinguish Mesa-based packages from vendor driver bundles. |
| Driver deployment | Apply supported packages through the available privileged path, with validation and recovery safeguards. |
| App profiles | Keep graphics choices scoped to the selected application wherever Android and the driver stack permit. |
| Patch workflow | Prepare and validate app patches without silently claiming that a renderer can be forced globally. |

## GPU and driver coverage

The current driver collection contains these families:

- **Qualcomm Adreno:** Mesa Turnip/Freedreno Vulkan packages and Qualcomm proprietary OpenGL/Vulkan driver bundles.
- **Arm Mali:** Mesa PanVK/Panfrost packages for Mali devices using the compatible mali_kbase kernel interface.

The uploaded package inventory and compatibility notes are maintained in [Driver compatibility](docs/DRIVER_COMPATIBILITY.md).

**This is multi-family support, not universal GPU support.** It does not imply support for every PowerVR, Immortalis, Xclipse, Mali, Adreno, or other GPU model. A package being readable or having a valid ELF header does not prove that it can run on a particular ROM, kernel, firmware, or device.

## Build from source

The Android Studio project snapshot is stored in SynaTools_Source_MultiGPU_Renderer.zip at the repository root.

1. Clone this repository.
2. Extract the source archive into a working directory.
3. Open that extracted directory in Android Studio, or build with the included Gradle wrapper:

```bash
unzip SynaTools_Source_MultiGPU_Renderer.zip -d SynaTools
cd SynaTools
chmod +x gradlew
./gradlew test assembleDebug
```

The GitHub Actions workflow also extracts the source archive, runs JVM tests, builds the debug APK, and publishes the APK as a workflow artifact.

## Safety notes

- Driver replacement can cause boot loops, broken graphics, or loss of display output. Keep a recovery route and a backup before applying system-level changes.
- Never combine unrelated vendor libraries or mix 32-bit and 64-bit ELF files.
- Proprietary Qualcomm packages are not automatically redistributable. The repository documents package identity and compatibility; it does not grant redistribution rights.
- Skia Vulkan/OpenGL preferences are advisory. Android does not provide a universal switch that can force every app to use a chosen Skia backend.
- Overclocking and voltage control are device/kernel dependent. SynaTools must not pretend that a UI toggle can change hardware limits when the kernel exposes no safe control.

## Project status

SynaTools is under active development. CI results and APK artifacts are available from the [Actions tab](https://github.com/synarwars/SYNZTOOLS/actions). A successful compile is not a substitute for testing on physical devices from each supported GPU family.

## Contributing

Bug reports should include the device model, SoC/GPU, Android version, ROM, kernel, ABI, driver package name, and diagnostic output. Do not attach proprietary firmware or vendor libraries unless you have permission to share them.

---

<p align="center"><sub>Built around measurable compatibility, clear diagnostics, and reversible changes.</sub></p>

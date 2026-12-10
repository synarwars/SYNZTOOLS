# SynaTools

<p align="center">
  <strong style="font-size:2em">SYN</strong><br/>
  <b>Android Performance & Graphics Studio</b><br/>
  A clean workspace for GPU drivers, game tuning, device controls, and per-app customization.
</p>

<p align="center">
  <a href="https://github.com/synarwars/SYNZTOOLS/actions"><img alt="Build" src="https://img.shields.io/github/actions/workflow/status/synarwars/SYNZTOOLS/android.yml?branch=main&style=flat-square&label=build"></a>
  <img alt="Android" src="https://img.shields.io/badge/Android-10%2B-3DDC84?style=flat-square&logo=android&logoColor=white">
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-Android-7F52FF?style=flat-square&logo=kotlin&logoColor=white">
  <img alt="Root and Shizuku" src="https://img.shields.io/badge/Access-Root%20%7C%20Shizuku%20%7C%20LSPosed-64748B?style=flat-square">
</p>

<p align="center">
  <b>Created by <a href="https://github.com/synarwars">@synarwars</a></b>
  · <a href="https://saweria.co/synarwars">Donate</a>
</p>

---

## The idea

SynaTools is being rebuilt as a modular Android toolkit. Its interface is designed around a minimal premium visual language: clear typography, calm surfaces, compact status cards, and a restrained accent color.

The app launcher name is **SynaTools**. Its launcher artwork uses a connected **SYN** monogram; the app identity and creator credit remain visible inside the application.

## Product areas

| Workspace | Planned capabilities |
|---|---|
| **Home** | Device overview, GPU/CPU information, live system status, quick actions |
| **Driver Lab** | Import and inspect driver archives, identify GPU families and ABIs, package metadata, install and remove supported driver payloads |
| **Patch Studio** | Per-app patch, unpatch, patch status, package selection, operation logs |
| **X Gaming Hub** | Game library, per-game profiles, FPS and performance overlay, display tuning, crosshair, gaming DNS, game configuration tools |
| **Performance** | Daily, Battery, Balanced and Gaming profiles; CPU/GPU controls exposed by the device |
| **Renderer Lab** | OpenGL/Vulkan and Skia-related preferences where the Android stack exposes them |
| **Device Tools** | Diagnostics, logs, storage/cache tools, automation and supported system controls |
| **Settings** | Root/Shizuku/LSPosed status, app preferences, backup of user configuration and reset controls |

## Driver collections used as development references

- **Arm Mali / PanVK:** Panfrost Vulkan packages.
- **Qualcomm Adreno:** Turnip/Freedreno packages and Adreno vendor driver collections.

Package support is implemented by backend and device interface, not by filename alone. Proprietary driver archives remain subject to their owners' redistribution terms. The project will not claim a GPU family is supported until the corresponding implementation and device tests exist.

## Access model

- **Non-root:** device information, supported public Android APIs, user-selected files, and Shizuku-backed operations.
- **Root:** system-level operations when the device and installed root solution authorize them.
- **LSPosed/Xposed:** optional per-process integrations for features that genuinely require process hooks.

Unavailable controls are shown as unavailable rather than presented as working switches. Patch and unpatch are explicit user actions, with state reporting and an undo path where the patch method supports it.

## Build

The new source tree is being organized for Android 10 (API 29) and newer, using Kotlin, Jetpack Compose, Gradle Kotlin DSL, and GitHub Actions.

The repository is under reconstruction. Until the new project source and CI workflow are committed and a build has passed, APK availability and feature completeness are **not yet claimed**.

## Contributing and diagnostics

When reporting an issue, include the device model, SoC/GPU, Android version, ROM, kernel, ABI, selected feature, and relevant SynaTools diagnostics. Do not upload proprietary driver binaries unless you have permission to redistribute them.

---

<p align="center">
  <sub>Designed for clarity. Built for control. Made to be reversible.</sub>
</p>

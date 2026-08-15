# AcFun.apk Research Module

**Languages:** English | [简体中文](README.zh-CN.md)

This repository preserves an LSPosed module created for the closed competition sample `AcFun.apk 1.9.5`.

The sample service is no longer available. The module is therefore published as a study reference only, not as a working service-access or download tool.

## What It Contains

The module demonstrates a compact Android extension structure:

- An LSPosed entry point scoped to the tested application.
- A small in-app control and task-management flow for media handling.
- Foreground-service notifications, queued work, retry handling, and download-record management.
- Coordination between Java-side Android code and an ARM64 native component.

The public source and release package do not include the target application, proxy code, certificate material, or development capture tools.

## Compatibility

| Item | Requirement |
| --- | --- |
| Target | `AcFun.apk 1.9.5` |
| Android | API 29 or later |
| Framework | LSPosed API 82 or later |
| Architecture | `arm64-v8a` |
| Device setup | A device environment capable of running LSPosed |

Compatibility is limited to the sample version above. It should not be expected to work with another application, another version, or a service that has been shut down.

## Installation

1. Install the module APK from the Release assets.
2. Enable the module in LSPosed and apply its requested scope.
3. Restart the affected application process when LSPosed requests it.

Release assets contain the module only. `AcFun.apk` is not included or distributed here.

## Implementation Notes

The module uses Android Java APIs, the LSPosed module interface, Android foreground-service and media-storage APIs, and a small ARM64 native component. The native portion is included to show how a Java module can coordinate with version-specific native code.

## Notice

This repository is provided solely for personal study and technical discussion. This repository is the only authorized distribution channel. Do not mirror, repost, redistribute, sell, sublicense, or publish this module or modified copies on other public platforms.

The author does not encourage modification, circumvention, or cracking of third-party software. Before using, studying, adapting, or testing any part of this project, make sure you have authorization from the relevant software copyright holder.

You assume all responsibility for your use of this material. The author is not responsible for data loss, device issues, account restrictions, legal consequences, or any other loss arising from use of the source code or release asset.

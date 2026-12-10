# GameInstaller

An Android app that unpacks Windows game installers **natively, without Winlator or Wine**, so the game files can be used by native Android ports (or copied to a Windows-compatibility layer later). Works on arm64 devices; the whole process runs in a foreground service with a progress notification.

> Use it only with game copies you legally own. The app does not download, crack or bypass anything: it only unpacks the installer files you point it to.

**Download the latest APK:** <https://github.com/blackorange-sketch/GameInstaller/releases/latest/download/GameInstaller.apk> (rebuilt by CI on every push to `main`).

## Supported installers

| Installer type | Notes |
|---|---|
| **Inno Setup 5.x** (incl. GOG offline installers) | Header parser, multi-slice `*-N.bin` chains, LZMA / LZMA2 (native, multi-threaded chunks), `{app}` files and `{tmp}` language/patch packs. |
| **Inno Setup + FreeArc** (typical repacks) | Archives are extracted with a bundled `unarc` (LZMA, AES-256, optional `srep`). Password is taken from the installer script when possible. |
| **Smart Install Maker** (`Setup.exe` + `pack2.pak` …) | CAB-chunk container spread over several volumes, extracted with a bundled libmspack-based tool. File names and folders are restored from the installer's own tables. |
| **ISO images** | One or more ISO 9660 (Joliet) images can be used as the source; needed parts are copied to a temporary folder next to the game and removed afterwards. |

Not supported: NSIS, InstallShield, WiX/MSI, UDF-only or raw 2352 images, `precomp`-processed data. For unknown installers the app prints a diagnostic of which signatures it found.

Game-specific helpers:
- **The Witcher 3 (GOG)**: choose the text language during install; the matching `user.settings` (`[Localization]`) is written next to the game, and the Russian voice pack installer (`patch_witcher3_ru_*.exe`) is supported (installs straight into the game folder).
- **Command & Conquer 3 / Red Alert 3 style repacks**: language variants can be selected, a `set_language.reg` is generated for Winlator.

## How to use

1. **Card 1 – "Where from":** pick the folder that contains the installer (`Setup.exe` and its `.bin` / `.pak` files), or one or more ISO images. Nothing is written there.
2. **Card 2 – "Where to":** pick a destination folder (remembered separately from the source) and a game folder name. Tick *install straight into the chosen folder* for patches and language packs.
3. **Card 3:** press *Install*. You can leave the app; a notification shows progress and the final result.

The app needs the **All files access** permission because the native extractors work with real file paths, not SAF URIs. Make sure the destination has enough free space (the check is done before extraction where the container size is known).

## How it works

- **Kotlin** parses the installer: Inno Setup header (adaptive flag layout, file locations, compiled script strings, language packs) and the Smart Install Maker trailer / string tables / file-name table.
- **`libunarc.so`** – FreeArc unpacker (`third_party/unarc`, patched for AES-256/CTR + password), built with the NDK in CI and run from `nativeLibraryDir`. `libsrep.so` is the optional `srep` decompressor.
- **`libgilzma.so`** – LZMA/LZMA2 decoder from the public-domain LZMA SDK, used for Inno slices.
- **`libsimcab.so`** – `third_party/simcab`: a small CLI around [libmspack](https://github.com/kyz/libmspack) that reads the headerless CAB chunks of Smart Install Maker across several volume files (chains of cabinets, split data blocks, MSZIP/LZX/Quantum).
- All native tools are cross-compiled for `arm64-v8a` by GitHub Actions (`.github/workflows/build.yml`) and packaged into `jniLibs`; the workflow also publishes the APK to the rolling `latest` release.

## Building

There is no local Android toolchain requirement: push to GitHub and download the artifact / release. To build locally you need JDK 17, Android SDK 34 and NDK 26.1; build the native tools as in the workflow (`third_party/unarc`, `srep`, `lzma`, `simcab`) into `app/src/main/jniLibs/arm64-v8a/`, then run `./gradlew :app:assembleDebug`.

## Limitations

- arm64 only. LZMA dictionaries up to ~700 MB need enough free RAM.
- Only data stored inside the installer files is extracted; actions that Windows installers do at install time (registry, shortcuts, redistributables) are not executed.
- The destination must be on shared storage reachable by path (internal storage or SD card).

## License

GameInstaller is licensed under the **GNU General Public License v3.0 or later** (see [`LICENSE`](LICENSE)). It bundles third-party code under compatible licenses; see [`THIRD_PARTY.md`](THIRD_PARTY.md).

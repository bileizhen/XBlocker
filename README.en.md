<div align="center">

# [XBlocker](https://github.com/bileizhen/XBlocker)

An LSPosed filtering module for the native X client on Android

<p>
  <a href="https://github.com/bileizhen/XBlocker/stargazers"><img src="https://img.shields.io/github/stars/bileizhen/XBlocker" alt="GitHub Stars"></a>
  <a href="https://github.com/bileizhen/XBlocker/issues"><img src="https://img.shields.io/github/issues/bileizhen/XBlocker" alt="GitHub Issues"></a>
  <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-green.svg" alt="MIT License"></a>
  <a href="https://developer.android.com/about/versions/pie"><img src="https://img.shields.io/badge/Android-9%2B-blue.svg" alt="Android 9+"></a>
  <a href="https://lsposed.org"><img src="https://img.shields.io/badge/LSPosed-API_101%2F102-orange.svg" alt="LSPosed API 101 / 102"></a>
  <a href="https://github.com/bileizhen/XBlocker/releases"><img src="https://img.shields.io/github/v/tag/bileizhen/XBlocker?label=release" alt="Latest Release"></a>
  <a href="https://github.com/bileizhen/XBlocker/releases"><img src="https://img.shields.io/github/downloads/bileizhen/XBlocker/total" alt="Downloads"></a>
</p>

<img src=".github/img/icon-512.png" width="96" alt="XBlocker">

<p><a href="README.md">简体中文</a> | <strong>English</strong></p>

</div>

## Introduction

XBlocker is an LSPosed filtering module for the native X client on Android. It matches rules locally on your device to hide spam replies, promoted content and selected categories, all inside the X process without sending content to any server.

The module looks for the known OkHttp GraphQL entry point first, uses DexKit feature matching and caching when that entry is unavailable, and falls back to Jackson / LoganSquare when needed. Unrecognized structures pass through unchanged.

Block promoted ads also controls SSP policy disabling, video ad-slot filtering and shared timeline-state filtering. History has a Video ads category; diagnostics show adapter status and actual removed slots. Discovery, hook installation and live policy interception have been checked on X 12.35.0; complete video-feed and cached-slot removal acceptance remains pending.

DexKit locates media menus, current media models and fields by stable features without a host-version allowlist. Results are cached by APK fingerprint and invalidated by package or matching-policy changes. APK discovery has passed for 12.16.3, 12.19.1, 12.23.1 and 12.35.0; real image/video downloads have been checked on 12.35.0. Older or future architecture changes can still require adaptation; unmatched menus retain their original behavior.

Native media viewer menus support downloading the current image or video—plus "Save all (N)" on multi-media posts—and profile menus offer "Download all media" across both the Media and Posts tabs (profile owner's own posts by default, with an optional toggle to include reposts & quotes). Downloads save to `/storage/emulated/0/DCIM/X/<userId>(@handle)/` (with one-click migration from legacy `Download/X/` and a default-on `.nomedia` toggle to hide downloads from the system gallery), and display a bottom-right "Saved" badge on feed cards, profile media grids, and the Profile Videos tab. Images use original size; videos use the highest-bitrate available MP4, streamed in X's foreground process with WorkManager fallback. Live streams, external YouTube videos and HLS-only media are unsupported. Per-file limits are 32 MiB for images and 512 MiB for videos.

After an APK update, the app discovers the entry point and shows the host/module versions, scan or cache results, and activation status. Fully close and reopen X after updating module code. No Root access is requested.

The code is hosted on [GitHub](https://github.com/bileizhen/XBlocker) and also published to the [LSPosed module repository](https://github.com/Xposed-Modules-Repo/io.github.bileizhen.xblocker).

> [!IMPORTANT]
> XBlocker is not affiliated with X, LSPosed or the rule-list maintainers. Filtering depends on X's internal interfaces, so some adapters may need updating as X releases new versions.

## Features

### Filtering rules

- Filters replies by default, with optional filtering for Home and Search timelines
- Block tweets containing keywords is off by default. When enabled, existing rules also match regular post text and expanded links even in reply-only mode; allowlists and cloud category switches still apply, and quoted content is not inspected
- Display names, usernames, promoted content and rule categories can be toggled independently
- Optional timeline repost blocking (off by default) removes reposts and keeps quote posts, independently of reply-only mode, keywords and the allowlist
- Keep profile reposts (on by default) preserves user-profile reposts when timeline repost blocking is enabled; turn it off to block profile reposts too
- Supports keywords, `/regex/flags` and an @username allowlist
- Rules can be imported, exported and tested in the app
- Cloud rules sync with [x-comment-blocker](https://github.com/amahteru/x-comment-blocker), with a bundled offline snapshot and manual or scheduled updates

### Multiple X versions

- Selects a filtering adapter from the host interfaces rather than a single version number
- Prefers OkHttp GraphQL, falling back to Jackson / LoganSquare
- Unrecognized structures pass through unchanged so the timeline is never damaged

### Live blocking status

- The native channel uses Android 16 live notification APIs; the system decides whether to display Xiaomi Super Island or OPlus Fluid Cloud
- The native channel does not inject focus notification parameters; focus notification conversion has a separate switch
- The X process reports and publishes live status directly, and the system clears it after a timeout, so no persistent background monitor is needed

### Diagnostics and updates

- View the module connection, data adapter, block counts and the latest 1000 records
- Search history by account or rule, filter by block type and browse by date; expand entries to read full rules and allowlist accounts blocked by rules
- Export diagnostics as a ZIP archive for bug reports
- Automatically checks GitHub stable releases on launch, with manual checks available at any time
- Download from GitHub or the `gh.dpik.top` mirror, then request installation by the system

### Interface and languages

- Miuix interface with light and dark themes, Monet colors, blur, Liquid Glass, predictive back gestures and global display scaling
- Hide the launcher icon in Settings; open XBlocker from LSPosed and turn the switch off to restore it
- Simplified Chinese, Traditional Chinese, English and a follow-system option, switchable in Settings; Android 13 and later also support the system's per-app language settings

## Compatibility

| Item | Support |
| --- | --- |
| Android | 9 (API 28) and later |
| Framework | LSPosed API 101 / 102 (e.g. JingMatrix Vector 2.1 / 2.2+; legacy API 100 unsupported) |
| FPA embedded loading | Separate `0.3.5-fpa.1` edition, reported usable by the user. See [FPA.md](FPA.md) for setup, validation scope and limitations. |
| Verified X versions | `12.16.3-release.0`, `12.23.1-prod.01`, `12.35.0-prod.01`, `12.45.1-prod.01`, `12.53.0-prod.01`, `12.54.3-prod.01` (on-device media download & Profile Videos badge verification for this release) |

## Installation

1. Download and install the APK from [Releases](https://github.com/bileizhen/XBlocker/releases).
2. Enable **XBlocker** in LSPosed and select **X** (`com.twitter.android`). Additionally select **System UI** (`com.android.systemui`) only when using focus notification conversion or the Xiaomi focus-unlock hook; the native Super Island / Fluid Cloud channel does not depend on focus notifications.
3. Force-stop X, then reopen it.
4. Open XBlocker and check the module connection and timeline counts under **Diagnostics**.

On first launch XBlocker shows a one-time guide that deep-links to the closest OEM settings page for enabling autostart and live activities.

> [!NOTE]
> Starting with 0.2.4 the LSPosed module package name is `io.github.bileizhen.xblocker`, to comply with the module repository's naming rules. Version 0.2.3 and earlier use the old package name: install the new package, enable its scope again in LSPosed, and uninstall the old one after confirming that the new one works. Both packages can coexist temporarily.

## FAQ

### Filtering only works while XBlocker stays in the background?

Starting with **0.3.8**, Standard XBlocker defaults to **zero-background mode** ("Sync on open"): the X process reads rules and the saved-media index directly through LSPosed `RemotePreferences`, `openRemoteFile`, and the local `HostConfigCache`, and posts live blocking capsules inside X without waking XBlocker. No associated launch permission or locked recent-app card is needed while browsing X; block history syncs automatically the next time you open XBlocker (or choose "Silent" mode to disable history sync entirely).

You only need to allow **XBlocker autostart / associated launch** if you manually switch Sync mode to the legacy **Live reporting** mode. Note also that Standard 0.3.8 targets modern **LSPosed API 101 / 102** (such as JingMatrix Vector 2.1 / 2.2+) and does not load on legacy API 100 builds—upgrade your LSPosed build or use the FPA edition if you are still on API 100.

### The module is loaded but shows "Reporting blocked" or `Unknown authority`

If you use an app-hiding tool such as HMA-OSS, make sure **X can see XBlocker** (`io.github.bileizhen.xblocker`): check the hiding rules, templates and Xposed module presets applied to X, then allow XBlocker or disable app hiding for X. Open XBlocker first, then force-stop and reopen X. Without reports, a zero count in the interface does not prove that filtering is inactive; check whether replies are actually hidden.

### How do I update?

**Check for updates on launch** is enabled by default in Settings, and you can also check manually at any time. When an update is available, select a server under **Download source** in the dialog. After downloading, tap **Request installation**. On Android 8 and later you must allow XBlocker to install unknown apps before the first installation.

### How do I change the interface language?

Choose Simplified Chinese, Traditional Chinese, English or follow-system under Settings → Language; on Android 13 and later you can also set a per-app language in system settings. Unsupported languages fall back to English, and switching languages does not affect rules, the allowlist or existing configuration. See [I18N.md](I18N.md) for translation maintenance.

### Which one-time settings are needed after install?

XBlocker guides you through enabling autostart and live activities on first launch. Autostart keeps the cloud rule list syncing in the background; live activities decide whether the blocking capsule can appear as Xiaomi Super Island or OPlus Fluid Cloud. The guide is shown once per install, and choosing "Not now" stops the prompt.

## Privacy

- Rules are matched locally on your device. Tweet text, account credentials, custom rules and the allowlist are not uploaded.
- Network access is used only for public rule lists, GitHub version checks, update downloads you choose, and image/video downloads you initiate from the X media menu (public X media CDNs).
- Diagnostic ZIP archives do not include custom rules, the allowlist or block history.

## Building from source

Requires JDK 21, Android SDK 37 and Build Tools 36.0.0. Create a local `local.properties` file, then run:

```powershell
.\gradlew.bat :core:test :app:assembleDebug :app:lintDebug
```

On-device tests:

```powershell
.\gradlew.bat :app:connectedDebugAndroidTest
```

> [!NOTE]
> If Windows reports `Unable to establish loopback connection`, use `scripts/build-local.ps1`. Use your own signing key for production releases.

## Contributing

- [Translation maintenance](I18N.md)
- [Third-party dependencies and licenses](THIRD_PARTY_NOTICES.md)
- [Full GPL-3.0 text](COPYING)

## License

XBlocker's original code is licensed under MIT. The interface and some components are ported from [SukiSU-Ultra v4.1.3](https://github.com/SukiSU-Ultra/SukiSU-Ultra/tree/v4.1.3), and the complete application is distributed under GPL-3.0; see [COPYING](COPYING). Sources and licenses for the rule list, Miuix, Xposed APIs and other dependencies are documented in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## Acknowledgements

- [LSPosed](https://github.com/LSPosed/LSPosed): the module runtime
- [x-comment-blocker](https://github.com/amahteru/x-comment-blocker): source of the cloud rule list
- [SukiSU-Ultra](https://github.com/SukiSU-Ultra/SukiSU-Ultra): source of the interface and some components
- [Miuix](https://github.com/compose-miuix-ui/miuix): interface component library
- [libxposed/service](https://github.com/libxposed/service): reference for the module service binder protocol

## Views

<div align="center">

![Views](https://count.getloli.com/@bileizhen_XBlocker?name=bileizhen_XBlocker&theme=original-new&padding=7&offset=0&align=center&scale=1&pixelated=1&darkmode=auto)

</div>

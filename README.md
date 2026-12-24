# MiPay HCE

[![Build](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/build.yml)
[![Release](https://github.com/AkinaHaruka/MiPayHCE/actions/workflows/release.yml/badge.svg)](https://github.com/AkinaHaruka/MiPayHCE/releases)

English | [简体中文](README_ZH.md)

MiPay HCE is an LSPosed module that lets you add Android HCE apps to Xiaomi MiPay's double-press power button card picker, Default Card, and Smart Card Selection.

## Wallet Hush (fork additions)

This fork adds **Wallet Hush**, which makes Google Wallet contactless payments look and feel like Xiaomi Mi Wallet:

- Hides Google Wallet's presentation screen while keeping the system fingerprint prompt.
- Mutes Google Wallet's own payment audio.
- Opens Mi Wallet's picker automatically when an NFC tap starts, even without double-pressing the power button.
- Parses the EMV APDU exchange and plays synthesized `paid` / `landed` sounds with haptic feedback.
- Draws an ambilight overlay around the card and a “Paid” success animation, then closes the picker with Mi Wallet's native card-up animation.
- Shows Mi Wallet's native Dynamic Island / Simple Swipe notification about 1.65 s after payment, expanded for 2 s, with card artwork, “Swiped successfully”, and the paid amount.

Every part is configurable in **Settings → Google Wallet Tap Experience**. The fork uses application ID `com.puhbu.wallethush` so it can be installed alongside upstream MiPay HCE, and adds `com.google.android.apps.walletnfcrel` to the LSPosed scopes.

## What it can do

- Scan installed HCE apps and inject them into MiPay's double-press picker, Default Card, and Smart Card Selection (including scheduled time-slot and geofence switching), even when your MiPay wallet has no real cards.
- Support screen-off and lockscreen tapping when set as the default HCE card, with MiPay's native swipe prompt or Dynamic Island notification and custom card thumbnails in Xiaomi Smart cards settings.
- Customize card names and covers using images from your gallery or Material 3 gradient colors.
- Set a custom 4-, 7-, or 10-byte hex UID per card, or use Android's default random UID.
- Support apps built with the Extended HCE Protocol to show multiple dynamic cards, custom covers, per-card UIDs, and custom ATS automatically.
- Reuse Xiaomi's native fingerprint prompt for lockscreen use or per-service mandatory verification.
- Forward ISO-DEP APDUs directly while a card is active, including smart card systems that do not send `SELECT AID` first.
- Use dual-slot routing recovery: exiting the double-press picker, switching back to a real card, or hitting the 65s timeout falls back to the default HCE card if one is set, or restores eSE routing otherwise. Virtual cards are injected read-only and never written to MiPay's database, Xiaomi Cloud, or eSE.
- Support Android 12+ dynamic color, light/dark themes, and English / Simplified Chinese.

## Requirements

- Xiaomi HyperOS / MIUI device with `com.miui.tsmclient` and `com.android.nfc` (or `com.google.android.nfc`)
- Google Wallet (`com.google.android.apps.walletnfcrel`) for the Wallet Hush features
- Android 10+ (API 29+)
- An LSPosed fork supporting libxposed API 102

## How to use

1. Download and install the APK from [Releases](https://github.com/AkinaHaruka/MiPayHCE/releases) or [Xposed Modules Repo](https://github.com/Xposed-Modules-Repo/com.akinachan.mipayhce).
2. Enable MiPay HCE in your LSPosed manager and select `com.miui.tsmclient`, `com.android.nfc` (or `com.google.android.nfc`), and `com.google.android.apps.walletnfcrel` in the module scope.
3. Restart those two processes or reboot your phone.
4. Open MiPay HCE and go to HCE Scanner:
   - For standard HCE apps, tap Add to MiPay to set a card name and cover. Custom UID profiles can be configured on the Cards tab.
   - For apps labeled `Extended · v2`, choose Add (Standard) or Add (Extended). Extended apps appear under Extended HCE Services on the Cards tab with card previews, refresh, enable/disable toggle, and removal.
5. Double-press the power button to open MiPay and swipe to your HCE card, or set it as your Default Card / add it to Smart Card Selection in Xiaomi Smart cards settings.

## Documentation and developer reference

For the Extended HCE Protocol, technical internals, and building from source, see the [documentation site](https://mipayhce.akinachan.com/en/):

- User guide: [mipayhce.akinachan.com/en/user/getting-started](https://mipayhce.akinachan.com/en/user/getting-started)
- Developer overview: [mipayhce.akinachan.com/en/dev/overview](https://mipayhce.akinachan.com/en/dev/overview)
- Enhance Protocol (v2): [mipayhce.akinachan.com/en/dev/enhance-protocol](https://mipayhce.akinachan.com/en/dev/enhance-protocol)
- Technical notes and building: [mipayhce.akinachan.com/en/dev/technical-notes](https://mipayhce.akinachan.com/en/dev/technical-notes)
- Hook reference: [mipayhce.akinachan.com/en/dev/hook-reference](https://mipayhce.akinachan.com/en/dev/hook-reference)
- Reference sample project: [AkinaHaruka/HCE-Emulator](https://github.com/AkinaHaruka/HCE-Emulator)

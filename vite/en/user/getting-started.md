# Getting started

MiPay HCE is an LSPosed module built on libxposed API 102 and Material 3. It injects installed Android HCE (`HostApduService`) apps into Xiaomi MiPay's double-press power button card picker (`com.miui.tsmclient`).

## Requirements

- Xiaomi HyperOS / MIUI device with `com.miui.tsmclient` and `com.android.nfc` (or `com.google.android.nfc`)
- Android 10+ (API 29+)
- An LSPosed fork supporting libxposed API 102

## Installation and activation

1. Install the APK from [GitHub Releases](https://github.com/AkinaHaruka/MiPayHCE/releases) or [Xposed Modules Repo](https://github.com/Xposed-Modules-Repo/com.puhboo.mipayhce), or build it from source via [Technical notes and building](/en/dev/technical-notes).
2. Enable MiPay HCE in LSPosed and select `com.miui.tsmclient` and `com.android.nfc` (or `com.google.android.nfc`) in the module scope.
3. Restart those processes or reboot the device.

## Adding HCE cards

Open MiPay HCE and go to HCE Scanner:

### Standard mode

For any standard `HostApduService`:

1. Pick the target service and tap Add to MiPay.
2. Set a card name and pick an image (auto-cropped to `1012×638` JPEG) or a gradient color.
3. Optionally set a 4-, 7-, or 10-byte hex UID override on the Cards tab (leaving it unset resets to Android's random UID).

### Extended mode

Services labeled `Extended · v2` offer both Add (Standard) and Add (Extended):

- Extended services appear under Extended HCE Services on the Cards tab with dynamic card previews, manual refresh, enable/disable toggle, and removal.
- Incompatible or unreachable services show a red `Unsupported` badge and disable Add (Extended).

## Usage and settings

- Double-press the power button and swipe to your HCE card. Injected cards still show up when the wallet has no real cards.
- In Xiaomi Smart cards settings, you can set an injected HCE card as your Default Card or use it with Smart Card Selection, scheduled time-slot switching, and geofencing. Both settings pages show your custom card thumbnails.
- With a default HCE card configured, screen-off and lockscreen tapping are supported and can trigger MiPay's native swipe prompt or Dynamic Island notification.
- Leaving the double-press picker, expanding the wallet, switching to a real card, or hitting the 65s timeout falls back to the default HCE card if one is set, or restores eSE routing otherwise. Toggling NFC or rebooting re-syncs the default HCE card automatically.
- In MiPay HCE Settings, you can enable lockscreen fingerprint verification (`requireDeviceUnlock="true"`), require fingerprint verification per service (for both standard and extended services), and view the supported Extend protocol version range.

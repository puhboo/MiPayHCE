# Enhance Protocol (v2)

A third-party `HostApduService` app adds extended mode by exporting a `ContentProvider`. MiPayHCE handles APDU routing, UID / ATS switching, and APDU forwarding, so the service's own APDU code stays as it is.

For a runnable sample project, see [AkinaHaruka/HCE-Emulator](https://github.com/AkinaHaruka/HCE-Emulator).

## What extended mode adds

Standard HCE services can only be added one at a time as a single static card. With this protocol:

- One `HostApduService` can return multiple cards dynamically inside MiPay.
- Each card can set its own 4-, 7-, or 10-byte fixed UID; switching cards applies it, and leaving it blank resets to Android's random UID.
- Each card can set a custom ISO 14443-4 ATS (`card_ats`, starting at `T0` without `TL`). Leaving it blank or passing an invalid value restores Android's default ATS. Passing a full ATS (`T0 != 0`) writes the header parameters and historical bytes. When you only have historical bytes (such as from Android's `IsoDep.getHistoricalBytes()`), prefix them with the fixed 4-byte zero header `00 00 00 00` to keep Android's default header and override only the historical bytes.
- `on_card_selected` (and optional `on_card_deselected`) report the active `card_id` so `processCommandApdu` can pick the right card logic.
- Cards can serve `content://` cover images (with a gradient fallback) and ask for MiPay's native fingerprint prompt per card.
- Changes made to your card list show up the next time MiPay opens (`1500 ms` debounce; previous cards stay cached on failure).

## 1. Manifest declaration

Add `com.puhboo.mipayhce.enhance_host_apdu_service` next to `host_apdu_service`, and export the matching `ContentProvider`:

```xml
<service
    android:name=".MyHceService"
    android:exported="true"
    android:permission="android.permission.BIND_NFC_SERVICE">
    <intent-filter>
        <action android:name="android.nfc.cardemulation.action.HOST_APDU_SERVICE" />
    </intent-filter>

    <meta-data
        android:name="android.nfc.cardemulation.host_apdu_service"
        android:resource="@xml/apduservice" />

    <meta-data
        android:name="com.puhboo.mipayhce.enhance_host_apdu_service"
        android:value="com.example.app.mipayhce.enhance" />
</service>

<provider
    android:name=".MyEnhanceProvider"
    android:authorities="com.example.app.mipayhce.enhance"
    android:exported="true" />
```

- If `android:value` is blank or `"true"`, MiPayHCE uses `${packageName}.mipayhce.enhance` as the default authority.
- Card objects do not include `aids`; AIDs come from the service's `@xml/apduservice`.

## 2. Protocol constants

| Item | Value |
| :--- | :--- |
| Meta-data name | `com.puhboo.mipayhce.enhance_host_apdu_service` |
| Supported range | `MIN_SUPPORTED_VERSION = 2`, `MAX_SUPPORTED_VERSION = 2` |
| Timeout / Debounce | `1500 ms` / `1500 ms` |
| Recommended cover size | `1012 × 638` px (`~1.586:1`) |

## 3. Methods (`ContentResolver.call`)

MiPayHCE calls `contentResolver.call(Uri.parse("content://<authority>"), method, arg, extras)`:

| `method` | Required | `arg` | `extras` Bundle | Return `Bundle` | Description |
| :--- | :---: | :--- | :--- | :--- | :--- |
| `get_protocol_version` | Yes | `null` | `service_name` (`String`) | `protocol_version` (`Int`) | Returns supported protocol version (`2`). |
| `get_cards` | Yes | `null` | `service_name` (`String`) | `cards` (`ArrayList<Bundle>`) | Returns virtual cards to inject into MiPay. |
| `on_card_selected` | Yes | `card_id` | `card_id`, `service_name`, `timestamp` | Optional | Notifies the service when a card is selected. |
| `on_card_deselected` | No | `card_id` | `card_id`, `service_name`, `timestamp` | Optional | Optional callback on deselect or picker close. |

## 4. Card object schema (`get_cards`)

| Key | Type | Required | Description |
| :--- | :--- | :---: | :--- |
| `card_id` | `String` | Yes | Unique card ID within the service (blank ignored; duplicates keep first). |
| `card_name` | `String` | No | Display name; falls back to `card_id` if blank. |
| `card_uid` | `String?` | No | 4-, 7-, or 10-byte hex UID (separators stripped). Empty or invalid resets to random UID. |
| `card_ats` | `String?` | No | ISO 14443-4 ATS hex string starting at `T0` (without `TL`, separators stripped). Blank, invalid, or all-zero values restore Android's default ATS. To override only historical bytes (`T0 == 0x00`), you must use the fixed 4-byte zero header `00 00 00 00` followed by 1 to 15 non-zero historical bytes (5 to 19 bytes total). Shorter `00` prefixes (`00 <hist>`, `00 00 <hist>`, `00 00 00 <hist>`) are rejected and fall back to the default ATS so they cannot be confused with historical bytes that start with `00`. A full ATS (`T0 != 0`, 1 to 19 bytes total, `T0` bit7 = `0`, 0 to 15 historical bytes) writes `TB(1)` (`0x58`), `TC(1)` (`0x5C`), and `LA_HIST_BY` (`0x59`); `T0` and `TA(1)` come from the NFCC hardware. |
| `cover_uri` | `String?` | No | `content://` image URI readable by `com.puhboo.mipayhce` and `com.miui.tsmclient`. |
| `auth_requirement` | `Int` | No | `0` = none (default), `1` = biometric required (MiPay native fingerprint). |
| `accent_color` | `Int` | No | Optional ARGB color int for the gradient fallback cover. |

## 5. Kotlin reference implementation

The snippets below show the minimum setup. For a complete working app, check [AkinaHaruka/HCE-Emulator](https://github.com/AkinaHaruka/HCE-Emulator).

### Shared state (`ActiveCardStore.kt`)

```kotlin
package com.example.app.hce

import java.util.concurrent.atomic.AtomicReference

object ActiveCardStore {
    private val activeCardId = AtomicReference<String?>(null)

    fun select(cardId: String?) {
        activeCardId.set(cardId)
    }

    fun deselect(cardId: String?) {
        if (cardId == null) activeCardId.set(null)
        else activeCardId.compareAndSet(cardId, null)
    }

    fun current(): String? = activeCardId.get()
}
```

### Provider (`MyEnhanceProvider.kt`)

```kotlin
package com.example.app.hce

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

class MyEnhanceProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return when (method) {
            METHOD_GET_PROTOCOL_VERSION -> Bundle().apply {
                putInt(KEY_PROTOCOL_VERSION, PROTOCOL_VERSION)
            }

            METHOD_GET_CARDS -> Bundle().apply {
                val cards = arrayListOf(
                    Bundle().apply {
                        putString(KEY_CARD_ID, "campus_01")
                        putString(KEY_CARD_NAME, "Campus Card")
                        putString(KEY_CARD_UID, "04 A1 B2 C3")
                        // Full ATS mode (non-zero T0, excluding TL): customizes TB(1)/TC(1) and historical bytes
                        putString(KEY_CARD_ATS, "78 80 90 02 20 90 00 00 00 00 00 04 A1 B2 C3")
                        // To override only historical bytes (e.g., from Android IsoDep.getHistoricalBytes()),
                        // the fixed 4-byte 00 placeholder header is required:
                        // putString(KEY_CARD_ATS, "00 00 00 00 20 90 00 00 00 00 00 04 A1 B2 C3")
                        putString(KEY_COVER_URI, "content://$AUTHORITY/covers/campus_01.jpg")
                        putInt(KEY_AUTH_REQUIREMENT, AUTH_NONE)
                        putInt(KEY_ACCENT_COLOR, Color.parseColor("#1A73E8"))
                    },
                    Bundle().apply {
                        putString(KEY_CARD_ID, "badge_02")
                        putString(KEY_CARD_NAME, "Office Badge")
                        // Omit KEY_CARD_UID / KEY_CARD_ATS to use Android random UID and default ATS
                        putInt(KEY_AUTH_REQUIREMENT, AUTH_BIOMETRIC)
                        putInt(KEY_ACCENT_COLOR, Color.parseColor("#006A6A"))
                    }
                )
                putParcelableArrayList(KEY_CARDS, cards)
            }

            METHOD_ON_CARD_SELECTED -> {
                val cardId = arg?.takeIf { it.isNotBlank() } ?: extras?.getString(KEY_CARD_ID)
                ActiveCardStore.select(cardId)
                Bundle.EMPTY
            }

            METHOD_ON_CARD_DESELECTED -> {
                val cardId = arg?.takeIf { it.isNotBlank() } ?: extras?.getString(KEY_CARD_ID)
                ActiveCardStore.deselect(cardId)
                Bundle.EMPTY
            }

            else -> super.call(method, arg, extras)
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (!mode.startsWith("r")) throw SecurityException("Read-only access only")
        val segments = uri.pathSegments
        if (segments.size != 2 || segments[0] != "covers") {
            throw FileNotFoundException("Unsupported URI: $uri")
        }
        val safeName = File(segments[1]).name
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val file = File(ctx.filesDir, "covers/$safeName")
        if (!file.isFile) throw FileNotFoundException("Cover not found: $safeName")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? =
        if (uri.lastPathSegment?.endsWith(".png", ignoreCase = true) == true) "image/png" else "image/jpeg"

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        const val AUTHORITY = "com.example.app.mipayhce.enhance"
        const val PROTOCOL_VERSION = 2

        const val METHOD_GET_PROTOCOL_VERSION = "get_protocol_version"
        const val METHOD_GET_CARDS = "get_cards"
        const val METHOD_ON_CARD_SELECTED = "on_card_selected"
        const val METHOD_ON_CARD_DESELECTED = "on_card_deselected"

        const val KEY_PROTOCOL_VERSION = "protocol_version"
        const val KEY_CARDS = "cards"
        const val KEY_SERVICE_NAME = "service_name"
        const val KEY_TIMESTAMP = "timestamp"

        const val KEY_CARD_ID = "card_id"
        const val KEY_CARD_NAME = "card_name"
        const val KEY_CARD_UID = "card_uid"
        const val KEY_CARD_ATS = "card_ats"
        const val KEY_COVER_URI = "cover_uri"
        const val KEY_AUTH_REQUIREMENT = "auth_requirement"
        const val KEY_ACCENT_COLOR = "accent_color"

        const val AUTH_NONE = 0
        const val AUTH_BIOMETRIC = 1
    }
}
```

### HCE service (`MyHceService.kt`)

```kotlin
package com.example.app.hce

import android.nfc.cardemulation.HostApduService
import android.os.Bundle

class MyHceService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val apdu = commandApdu ?: return SW_UNKNOWN
        return when (ActiveCardStore.current()) {
            "campus_01" -> handleCampusApdu(apdu)
            "badge_02" -> handleBadgeApdu(apdu)
            else -> handleDefaultApdu(apdu)
        }
    }

    override fun onDeactivated(reason: Int) {}

    private fun handleCampusApdu(apdu: ByteArray): ByteArray = SW_OK
    private fun handleBadgeApdu(apdu: ByteArray): ByteArray = SW_OK
    private fun handleDefaultApdu(apdu: ByteArray): ByteArray = SW_OK

    companion object {
        private val SW_OK = byteArrayOf(0x90.toByte(), 0x00.toByte())
        private val SW_UNKNOWN = byteArrayOf(0x6F.toByte(), 0x00.toByte())
    }
}
```

## 6. Constraints

- `get_protocol_version` and `get_cards` time out after `1500 ms`. Do not run network calls or heavy I/O inside `call()`.
- Do not add an `android:readPermission` that blocks `com.miui.tsmclient` or `com.puhboo.mipayhce`.
- Sanitize filenames in `openFile()` (for example `File(name).name`) to avoid path traversal.
- Callbacks run sequentially on one background thread: `on_card_deselected` before `on_card_selected`. Multi-process apps should store the active card ID in persistent storage or IPC rather than an in-memory singleton.
- Versions outside `MIN..MAX` (`2..2`) or failed calls show a red `Unsupported` badge in the scanner and disable Add (Extended).

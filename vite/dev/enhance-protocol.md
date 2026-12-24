# 扩展 HCE 协议（v2）

第三方 `HostApduService` 应用导出一个 `ContentProvider` 后，就能接入 MiPayHCE 扩展模式。APDU 路由、UID / ATS 切换和 APDU 转发由 MiPayHCE 处理，原有 HCE 服务的 APDU 逻辑保持不变。

完整可运行的样板项目见 [AkinaHaruka/HCE-Emulator](https://github.com/AkinaHaruka/HCE-Emulator)。

## 支持的能力

标准 HCE 服务只能作为单张静态卡面手动添加，扩展协议支持：

- 一个 `HostApduService` 在 MiPay 选卡页动态返回多张卡片。
- 每张卡片单独配置 4、7 或 10 字节固定 UID；切卡时自动应用，留空时重置为 Android 随机 UID。
- 每张卡片可以按需配置自定义 ISO 14443-4 ATS（`card_ats`，从 `T0` 开始，不含 `TL`）。留空或格式非法时恢复 Android 默认 ATS；传入完整 ATS（`T0 != 0`）时写入自定义参数；若只拿得到历史字节（例如通过 Android `IsoDep.getHistoricalBytes()` 读卡），用固定 4 字节 `00 00 00 00` 占位开头即可只覆盖历史字节。
- 通过 `on_card_selected`（和可选的 `on_card_deselected`）通知当前选中的 `card_id`，方便 `processCommandApdu` 切换对应卡片逻辑。
- 通过 `content://` 提供卡面图片（加载失败或未提供时回退渐变色），并按卡指定是否触发 MiPay 原生指纹验证。
- 应用内更新卡片列表后，下次打开 MiPay 时重新拉取（`1500 ms` 防抖，调用失败时保留缓存）。

## 1. Manifest 声明

在原有的 `host_apdu_service` `<meta-data>` 旁边声明 `com.puhboo.mipayhce.enhance_host_apdu_service`，并导出对应的 `ContentProvider`：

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

- `android:value` 留空或填 `"true"` 时，默认 authority 为 `${packageName}.mipayhce.enhance`。
- 卡对象里没有 `aids` 字段，AID 直接复用服务 `@xml/apduservice` 的静态声明。

## 2. 协议常量

| 项目 | 值 |
| :--- | :--- |
| Meta-data 名称 | `com.puhboo.mipayhce.enhance_host_apdu_service` |
| 支持版本范围 | `MIN_SUPPORTED_VERSION = 2`，`MAX_SUPPORTED_VERSION = 2` |
| 单次查询超时 / 防抖 | `1500 ms` / `1500 ms` |
| 推荐卡面尺寸 | `1012 × 638` px（约 `1.586:1`） |

## 3. 接口定义（`ContentResolver.call`）

MiPayHCE 调用 `contentResolver.call(Uri.parse("content://<authority>"), method, arg, extras)`：

| `method` | 必选 | `arg` | `extras` Bundle | 返回 `Bundle` | 说明 |
| :--- | :---: | :--- | :--- | :--- | :--- |
| `get_protocol_version` | 是 | `null` | `service_name` (`String`) | `protocol_version` (`Int`) | 返回当前支持的扩展协议版本（`2`） |
| `get_cards` | 是 | `null` | `service_name` (`String`) | `cards` (`ArrayList<Bundle>`) | 返回可注入 MiPay 的卡对象列表 |
| `on_card_selected` | 是 | `card_id` | `card_id`, `service_name`, `timestamp` | 可选 | 切到某张卡时异步通知目标服务 |
| `on_card_deselected` | 否 | `card_id` | `card_id`, `service_name`, `timestamp` | 可选 | 切走或关闭 MiPay 时通知；未实现时忽略异常 |

## 4. 卡对象字段（`get_cards`）

| Key | 类型 | 必填 | 说明 |
| :--- | :--- | :---: | :--- |
| `card_id` | `String` | 是 | 服务内唯一卡编号（空条目忽略，重复 ID 保留首条） |
| `card_name` | `String` | 否 | 卡面名称，为空时回退使用 `card_id` |
| `card_uid` | `String?` | 否 | 4 / 7 / 10 字节十六进制 UID（自动过滤分隔符）；为空或非法时重置为随机 UID |
| `card_ats` | `String?` | 否 | ISO 14443-4 ATS 十六进制字符串（从 `T0` 开始，不含 `TL`，自动忽略分隔符）。留空、非法或全零时恢复 Android 默认 ATS。只覆盖历史字节时（`T0 == 0x00`），必须用定长 4 字节全零头 `00 00 00 00` 接 1 到 15 字节非全零历史字节（总长 5 到 19 字节），更短的 `00` 前缀（如 `00 <hist>`、`00 00 <hist>`、`00 00 00 <hist>`）一律判为非法并回退默认 ATS，防止与 `00` 开头的历史字节混淆。完整 ATS（`T0 != 0`，总长 1 到 19 字节，`T0` bit7 为 `0`，历史字节 0 到 15 字节）通过 NCI 写入 `TB(1)`（`0x58`）、`TC(1)`（`0x5C`）和 `LA_HIST_BY`（`0x59`），`T0` 与 `TA(1)` 由 NFCC 硬件决定 |
| `cover_uri` | `String?` | 否 | `content://` 卡面 URI，需同时允许 `com.puhboo.mipayhce` 和 `com.miui.tsmclient` 读取 |
| `auth_requirement` | `Int` | 否 | `0` = 无（默认），`1` = 需生物识别（复用 MiPay 原生指纹） |
| `accent_color` | `Int` | 否 | ARGB 整型颜色，无卡面图或读取失败时用于渐变兜底 |

## 5. Kotlin 参考实现

下面的代码展示了最小接入结构。完整的工程代码可参考 [AkinaHaruka/HCE-Emulator](https://github.com/AkinaHaruka/HCE-Emulator)。

### 状态共享（`ActiveCardStore.kt`）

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

### Provider 实现（`MyEnhanceProvider.kt`）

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
                        putString(KEY_CARD_NAME, "校园卡")
                        putString(KEY_CARD_UID, "04 A1 B2 C3")
                        // 完整 ATS 模式（非零 T0，不含 TL）：同时自定义 TB(1)/TC(1) 与历史字节
                        putString(KEY_CARD_ATS, "78 80 90 02 20 90 00 00 00 00 00 04 A1 B2 C3")
                        // 若仅需覆盖历史字节（如通过 Android IsoDep.getHistoricalBytes() 读卡），必须填满定长 4 字节 00 占位头：
                        // putString(KEY_CARD_ATS, "00 00 00 00 20 90 00 00 00 00 00 04 A1 B2 C3")
                        putString(KEY_COVER_URI, "content://$AUTHORITY/covers/campus_01.jpg")
                        putInt(KEY_AUTH_REQUIREMENT, AUTH_NONE)
                        putInt(KEY_ACCENT_COLOR, Color.parseColor("#1A73E8"))
                    },
                    Bundle().apply {
                        putString(KEY_CARD_ID, "badge_02")
                        putString(KEY_CARD_NAME, "门禁工牌")
                        // 不传 KEY_CARD_UID / KEY_CARD_ATS 即使用 Android 默认随机 UID 和默认 ATS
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

### HCE 服务（`MyHceService.kt`）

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

## 6. 约束与注意事项

- `get_protocol_version` 和 `get_cards` 的单次超时是 `1500 ms`，别在 `call()` 里发网络请求或做耗时 IO。
- `<provider>` 上不要加会拦住 `com.miui.tsmclient` 或 `com.puhboo.mipayhce` 的 `android:readPermission`。
- `openFile()` 里先净化文件名（例如 `File(name).name`），避免路径穿越。
- 回调在单线程队列里按顺序跑：先 `on_card_deselected`，再 `on_card_selected`。多进程应用用持久化或 IPC 共享当前选中的卡，别只放内存单例里。
- 返回的版本号不在 `MIN..MAX`（当前 `2..2`）范围内，或者调用失败时，扫描页会显示红色 `Unsupported` 并禁用扩展添加按钮。

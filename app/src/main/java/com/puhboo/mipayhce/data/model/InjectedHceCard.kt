package com.puhboo.mipayhce.data.model

import com.puhboo.mipayhce.data.constants.SharedConstants
import org.json.JSONArray
import org.json.JSONObject

data class InjectedHceCard(
    val id: String,
    val cardName: String,
    val packageName: String,
    val serviceClassName: String,
    val aids: List<String>,
    val coverFileName: String? = null,
    val accentColor: Int = SharedConstants.PRESET_ACCENT_COLORS.first(),
    val enabled: Boolean = true,
    val requireDeviceUnlock: Boolean = false,
    val uidProfiles: List<UidProfile> = emptyList(),
    val activeUidProfileId: String? = null
) {
    val syntheticAid: String
        get() = SharedConstants.AID_PREFIX + id

    val serviceKey: String
        get() = "$packageName/$serviceClassName"

    val activeUidProfile: UidProfile?
        get() = activeUidProfileId?.let { id -> uidProfiles.firstOrNull { it.id == id } }

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("cardName", cardName)
        put("packageName", packageName)
        put("serviceClassName", serviceClassName)
        put("aids", JSONArray(aids))
        put("coverFileName", coverFileName ?: JSONObject.NULL)
        put("accentColor", accentColor)
        put("enabled", enabled)
        put("requireDeviceUnlock", requireDeviceUnlock)
        put("uidProfiles", JSONArray().apply {
            uidProfiles.forEach { put(it.toJsonObject()) }
        })
        put("activeUidProfileId", activeUidProfileId ?: JSONObject.NULL)
    }

    companion object {
        fun fromJsonObject(obj: JSONObject): InjectedHceCard? {
            val id = obj.optString("id", "").takeIf { it.isNotEmpty() } ?: return null
            val packageName = obj.optString("packageName", "").takeIf { it.isNotEmpty() } ?: return null
            val serviceClassName = obj.optString("serviceClassName", "").takeIf { it.isNotEmpty() } ?: return null
            val aidsArray = obj.optJSONArray("aids")
            val aids = buildList {
                if (aidsArray != null) {
                    for (i in 0 until aidsArray.length()) {
                        val aid = aidsArray.optString(i, "").trim()
                        if (aid.isNotEmpty()) add(aid)
                    }
                }
            }
            val rawCover = obj.optString("coverFileName", "")
            val profilesArray = obj.optJSONArray("uidProfiles")
            val uidProfiles = buildList {
                if (profilesArray != null) {
                    for (i in 0 until profilesArray.length()) {
                        val item = profilesArray.optJSONObject(i) ?: continue
                        UidProfile.fromJsonObject(item)?.let(::add)
                    }
                }
            }
            val rawActiveUidId = obj.optString("activeUidProfileId", "")
                .takeIf { it.isNotEmpty() && it != "null" }
            return InjectedHceCard(
                id = id,
                cardName = obj.optString("cardName", packageName),
                packageName = packageName,
                serviceClassName = serviceClassName,
                aids = aids,
                coverFileName = rawCover.takeIf { it.isNotEmpty() && it != "null" },
                accentColor = obj.optInt("accentColor", SharedConstants.PRESET_ACCENT_COLORS.first()),
                enabled = obj.optBoolean("enabled", true),
                requireDeviceUnlock = obj.optBoolean("requireDeviceUnlock", false),
                uidProfiles = uidProfiles,
                activeUidProfileId = rawActiveUidId
            )
        }

        fun listToJson(cards: List<InjectedHceCard>): String {
            val arr = JSONArray()
            cards.forEach { arr.put(it.toJsonObject()) }
            return arr.toString()
        }

        fun listFromJson(json: String?): List<InjectedHceCard> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(json)
                buildList {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        fromJsonObject(item)?.let(::add)
                    }
                }
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }
}

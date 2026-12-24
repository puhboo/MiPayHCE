package com.puhboo.mipayhce.xposed.common

import android.os.Build

object HyperOsVersion {
    private val osMajorRegex = Regex("^OS(\\d+)", RegexOption.IGNORE_CASE)

    fun readOsVersionName(): String {
        return try {
            val sysProps = Class.forName("android.os.SystemProperties")
            val get = sysProps.getDeclaredMethod("get", String::class.java, String::class.java)
            (get.invoke(null, "ro.mi.os.version.name", "") as? String).orEmpty().trim()
        } catch (_: Throwable) {
            ""
        }
    }

    fun isHyperOs4OrHigher(): Boolean {
        val versionName = readOsVersionName()
        val major = osMajorRegex.find(versionName)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (major != null) {
            return major >= 4
        }
        return Build.VERSION.SDK_INT >= 37
    }

    fun describe(): String {
        val versionName = readOsVersionName()
        return if (versionName.isNotEmpty()) {
            "$versionName (SDK ${Build.VERSION.SDK_INT})"
        } else {
            "unknown (SDK ${Build.VERSION.SDK_INT})"
        }
    }
}

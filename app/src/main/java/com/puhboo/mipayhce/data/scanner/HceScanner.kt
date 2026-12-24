package com.puhboo.mipayhce.data.scanner

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.XmlResourceParser
import android.nfc.cardemulation.HostApduService
import com.puhboo.mipayhce.data.model.HceServiceInfo
import com.puhboo.mipayhce.enhance.EnhanceProtocol
import com.puhboo.mipayhce.enhance.EnhanceServiceClient
import org.xmlpull.v1.XmlPullParser

object HceScanner {
    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

    fun scanInstalledServices(context: Context): List<HceServiceInfo> {
        val pm = context.packageManager
        val intent = Intent(HostApduService.SERVICE_INTERFACE)
        val flags = PackageManager.GET_META_DATA or PackageManager.MATCH_ALL
        val resolveInfos = pm.queryIntentServices(intent, flags)

        val result = ArrayList<HceServiceInfo>(resolveInfos.size)
        for (ri in resolveInfos) {
            val si = ri.serviceInfo ?: continue
            val packageName = si.packageName ?: continue
            val serviceName = si.name ?: continue

            val appName = try {
                pm.getApplicationLabel(si.applicationInfo).toString()
            } catch (_: Throwable) {
                packageName
            }
            val serviceLabel = try {
                si.loadLabel(pm).toString().ifBlank { serviceName.substringAfterLast('.') }
            } catch (_: Throwable) {
                serviceName.substringAfterLast('.')
            }

            var description = ""
            var requireDeviceUnlock = false
            var category = "other"
            val aids = LinkedHashSet<String>()

            var parser: XmlResourceParser? = null
            try {
                parser = si.loadXmlMetaData(pm, HostApduService.SERVICE_META_DATA)
                if (parser != null) {
                    var eventType = parser.eventType
                    var currentGroupCategory: String? = null
                    while (eventType != XmlPullParser.END_DOCUMENT) {
                        when (eventType) {
                            XmlPullParser.START_TAG -> {
                                when (parser.name) {
                                    "host-apdu-service" -> {
                                        description = readStringAttr(pm, packageName, parser, "description")
                                        val unlockAttr = parser.getAttributeValue(ANDROID_NS, "requireDeviceUnlock")
                                        if (unlockAttr != null) {
                                            requireDeviceUnlock = unlockAttr.equals("true", ignoreCase = true)
                                        }
                                    }

                                    "aid-group" -> {
                                        val cat = parser.getAttributeValue(ANDROID_NS, "category")
                                        if (!cat.isNullOrBlank()) {
                                            currentGroupCategory = cat
                                            if (cat == "payment") {
                                                category = "payment"
                                            }
                                        }
                                        if (description.isBlank()) {
                                            description = readStringAttr(pm, packageName, parser, "description")
                                        }
                                    }

                                    "aid-filter", "aid-prefix-filter", "aid-subset-filter" -> {
                                        val aid = parser.getAttributeValue(ANDROID_NS, "name")
                                            ?: parser.getAttributeValue(null, "name")
                                        if (!aid.isNullOrBlank()) {
                                            aids.add(aid.trim().uppercase())
                                        }
                                    }
                                }
                            }

                            XmlPullParser.END_TAG -> {
                                if (parser.name == "aid-group") {
                                    currentGroupCategory = null
                                }
                            }
                        }
                        eventType = parser.next()
                    }
                    if (category != "payment" && !currentGroupCategory.isNullOrBlank()) {
                        category = currentGroupCategory
                    }
                }
            } catch (_: Throwable) {
                // Ignore malformed XML metadata from third-party apps
            } finally {
                try {
                    parser?.close()
                } catch (_: Throwable) {
                }
            }

            val metaData = si.metaData
            val isEnhanced = metaData?.containsKey(EnhanceProtocol.META_DATA_ENHANCE) == true
            var enhanceAuthority: String? = null
            var enhanceVersion: Int? = null
            var isEnhanceCompatible = false
            if (isEnhanced) {
                val rawValue = try {
                    @Suppress("DEPRECATION")
                    metaData?.get(EnhanceProtocol.META_DATA_ENHANCE)?.toString()
                } catch (_: Throwable) {
                    null
                }
                val authority = EnhanceProtocol.resolveAuthority(packageName, rawValue)
                val version = EnhanceServiceClient.queryProtocolVersion(context, authority, serviceName)
                enhanceAuthority = authority
                enhanceVersion = version
                isEnhanceCompatible = EnhanceProtocol.isVersionCompatible(version)
            }

            result.add(
                HceServiceInfo(
                    packageName = packageName,
                    serviceClassName = serviceName,
                    appName = appName,
                    serviceLabel = serviceLabel,
                    description = description,
                    aids = aids.toList(),
                    category = category,
                    requireDeviceUnlock = requireDeviceUnlock,
                    isEnhanced = isEnhanced,
                    enhanceAuthority = enhanceAuthority,
                    enhanceVersion = enhanceVersion,
                    isEnhanceCompatible = isEnhanceCompatible
                )
            )
        }

        return result.sortedWith(
            compareBy<HceServiceInfo>(
                { !it.isEnhanced },
                { it.category != "payment" },
                { it.appName.lowercase() },
                { it.serviceLabel.lowercase() }
            )
        )
    }

    private fun readStringAttr(
        pm: PackageManager,
        packageName: String,
        parser: XmlResourceParser,
        attrName: String
    ): String {
        val resId = parser.getAttributeResourceValue(ANDROID_NS, attrName, 0)
        if (resId != 0) {
            return try {
                pm.getResourcesForApplication(packageName).getString(resId)
            } catch (_: Throwable) {
                ""
            }
        }
        return parser.getAttributeValue(ANDROID_NS, attrName) ?: ""
    }
}

package com.akinachan.mipayhce.data.bridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.data.model.WalletHushConfig
import com.akinachan.mipayhce.enhance.EnhancedHceServiceConfig
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

data class XposedStatus(
    val connected: Boolean = false,
    val frameworkName: String = "",
    val frameworkVersion: String = "",
    val apiVersion: Int = 0,
    val remoteCapable: Boolean = false
)

object XposedServiceBridge {
    private const val TAG = "MiPayHCE-Bridge"

    @Volatile
    private var xposedService: XposedService? = null

    private val _status = MutableStateFlow(XposedStatus())
    val status: StateFlow<XposedStatus> = _status.asStateFlow()

    fun init(appContext: Context) {
        try {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    xposedService = service
                    val remoteCapable = (service.frameworkProperties and XposedService.PROP_CAP_REMOTE) != 0L
                    _status.value = XposedStatus(
                        connected = true,
                        frameworkName = service.frameworkName,
                        frameworkVersion = service.frameworkVersion,
                        apiVersion = service.apiVersion,
                        remoteCapable = remoteCapable
                    )
                    Log.i(TAG, "Bound to ${service.frameworkName} ${service.frameworkVersion} (API ${service.apiVersion}, remote=$remoteCapable)")
                    syncLocalToRemote(appContext)
                }

                override fun onServiceDied(service: XposedService) {
                    if (xposedService === service) {
                        xposedService = null
                    }
                    _status.value = XposedStatus(connected = false)
                    Log.w(TAG, "XposedService died")
                }
            })
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to register XposedService listener", t)
        }
    }

    fun getLocalCoversDir(context: Context): File {
        val dir = File(context.filesDir, SharedConstants.LOCAL_COVERS_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getLocalCoverFile(context: Context, fileName: String): File {
        return File(getLocalCoversDir(context), fileName)
    }

    fun loadLocalCards(context: Context): List<InjectedHceCard> {
        val prefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        val json = prefs.getString(SharedConstants.KEY_CARDS_JSON, null)
        return InjectedHceCard.listFromJson(json)
    }

    fun saveCards(context: Context, cards: List<InjectedHceCard>) {
        val json = InjectedHceCard.listToJson(cards)
        val localPrefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        localPrefs.edit().putString(SharedConstants.KEY_CARDS_JSON, json).apply()

        val service = xposedService ?: return
        try {
            val remotePrefs = service.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs.edit().putString(SharedConstants.KEY_CARDS_JSON, json).apply()
            Log.i(TAG, "Synced ${cards.size} card(s) to remote preferences")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write remote preferences", t)
        }
    }

    fun loadLocalEnhancedServices(context: Context): List<EnhancedHceServiceConfig> {
        val prefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        val json = prefs.getString(SharedConstants.KEY_ENHANCED_SERVICES_JSON, null)
        return EnhancedHceServiceConfig.listFromJson(json)
    }

    fun saveEnhancedServices(context: Context, services: List<EnhancedHceServiceConfig>) {
        val json = EnhancedHceServiceConfig.listToJson(services)
        val localPrefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        localPrefs.edit().putString(SharedConstants.KEY_ENHANCED_SERVICES_JSON, json).apply()

        val service = xposedService ?: return
        try {
            val remotePrefs = service.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs.edit().putString(SharedConstants.KEY_ENHANCED_SERVICES_JSON, json).apply()
            Log.i(TAG, "Synced ${services.size} enhanced service(s) to remote preferences")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write enhanced services to remote preferences", t)
        }
    }

    fun loadRequireFpWhenLocked(context: Context): Boolean {
        val prefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        return prefs.getBoolean(SharedConstants.KEY_REQUIRE_FP_WHEN_LOCKED, true)
    }

    fun saveRequireFpWhenLocked(context: Context, enabled: Boolean) {
        val localPrefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        localPrefs.edit().putBoolean(SharedConstants.KEY_REQUIRE_FP_WHEN_LOCKED, enabled).apply()

        val service = xposedService ?: return
        try {
            val remotePrefs = service.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs.edit().putBoolean(SharedConstants.KEY_REQUIRE_FP_WHEN_LOCKED, enabled).apply()
            Log.i(TAG, "Synced requireFpWhenLocked=$enabled to remote preferences")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write requireFpWhenLocked to remote preferences", t)
        }
    }

    fun loadForcedFpServices(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        val raw = prefs.getString(SharedConstants.KEY_FORCED_FP_SERVICES, null)
        return parseStringSetJson(raw)
    }

    fun saveForcedFpServices(context: Context, serviceKeys: Set<String>) {
        val json = JSONArray(serviceKeys.toList()).toString()
        val localPrefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        localPrefs.edit().putString(SharedConstants.KEY_FORCED_FP_SERVICES, json).apply()

        val service = xposedService ?: return
        try {
            val remotePrefs = service.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs.edit().putString(SharedConstants.KEY_FORCED_FP_SERVICES, json).apply()
            Log.i(TAG, "Synced ${serviceKeys.size} forced-FP service(s) to remote preferences")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write forcedFpServices to remote preferences", t)
        }
    }

    fun loadWalletHushConfig(context: Context): WalletHushConfig {
        val prefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        return WalletHushConfig(
            enabled = prefs.getBoolean(SharedConstants.KEY_WALLET_HUSH_ENABLED, true),
            hideWalletUi = prefs.getBoolean(SharedConstants.KEY_WALLET_HUSH_HIDE_UI, true),
            muteWalletAudio = prefs.getBoolean(SharedConstants.KEY_WALLET_HUSH_MUTE_AUDIO, true),
            autoOpenPicker = prefs.getBoolean(SharedConstants.KEY_WALLET_HUSH_AUTO_OPEN_PICKER, true),
            tapSounds = prefs.getBoolean(SharedConstants.KEY_WALLET_HUSH_SOUNDS, true),
            tapAnimation = prefs.getBoolean(SharedConstants.KEY_WALLET_HUSH_ANIMATION, true),
            islandNotification = prefs.getBoolean(SharedConstants.KEY_WALLET_HUSH_ISLAND, true)
        )
    }

    fun saveWalletHushConfig(context: Context, config: WalletHushConfig) {
        val localPrefs = context.getSharedPreferences(SharedConstants.PREFS_GROUP, Context.MODE_PRIVATE)
        val editor = localPrefs.edit()
            .putBoolean(SharedConstants.KEY_WALLET_HUSH_ENABLED, config.enabled)
            .putBoolean(SharedConstants.KEY_WALLET_HUSH_HIDE_UI, config.hideWalletUi)
            .putBoolean(SharedConstants.KEY_WALLET_HUSH_MUTE_AUDIO, config.muteWalletAudio)
            .putBoolean(SharedConstants.KEY_WALLET_HUSH_AUTO_OPEN_PICKER, config.autoOpenPicker)
            .putBoolean(SharedConstants.KEY_WALLET_HUSH_SOUNDS, config.tapSounds)
            .putBoolean(SharedConstants.KEY_WALLET_HUSH_ANIMATION, config.tapAnimation)
            .putBoolean(SharedConstants.KEY_WALLET_HUSH_ISLAND, config.islandNotification)
        editor.apply()

        val service = xposedService ?: return
        try {
            val remotePrefs = service.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs.edit()
                .putBoolean(SharedConstants.KEY_WALLET_HUSH_ENABLED, config.enabled)
                .putBoolean(SharedConstants.KEY_WALLET_HUSH_HIDE_UI, config.hideWalletUi)
                .putBoolean(SharedConstants.KEY_WALLET_HUSH_MUTE_AUDIO, config.muteWalletAudio)
                .putBoolean(SharedConstants.KEY_WALLET_HUSH_AUTO_OPEN_PICKER, config.autoOpenPicker)
                .putBoolean(SharedConstants.KEY_WALLET_HUSH_SOUNDS, config.tapSounds)
                .putBoolean(SharedConstants.KEY_WALLET_HUSH_ANIMATION, config.tapAnimation)
                .putBoolean(SharedConstants.KEY_WALLET_HUSH_ISLAND, config.islandNotification)
                .apply()
            Log.i(TAG, "Synced Wallet Hush config to remote preferences")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to write Wallet Hush remote preferences", t)
        }
    }

    fun saveCoverImage(context: Context, fileName: String, bitmap: Bitmap): Boolean {
        return try {
            val localFile = getLocalCoverFile(context, fileName)
            FileOutputStream(localFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            pushCoverFileToRemote(fileName, localFile)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to save cover image $fileName", t)
            false
        }
    }

    fun loadLocalCoverBitmap(context: Context, fileName: String?): Bitmap? {
        if (fileName.isNullOrBlank()) return null
        val file = getLocalCoverFile(context, fileName)
        if (!file.exists()) return null
        return try {
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (_: Throwable) {
            null
        }
    }

    fun deleteCoverImage(context: Context, fileName: String?) {
        if (fileName.isNullOrBlank()) return
        try {
            val localFile = getLocalCoverFile(context, fileName)
            if (localFile.exists()) localFile.delete()
        } catch (_: Throwable) {
        }
        val service = xposedService ?: return
        try {
            service.deleteRemoteFile(fileName)
        } catch (_: Throwable) {
        }
    }

    private fun parseStringSetJson(json: String?): Set<String> {
        if (json.isNullOrBlank()) return emptySet()
        return try {
            val arr = JSONArray(json)
            buildSet {
                for (i in 0 until arr.length()) {
                    val value = arr.optString(i, "").trim()
                    if (value.isNotEmpty()) add(value)
                }
            }
        } catch (_: Throwable) {
            emptySet()
        }
    }

    private fun syncLocalToRemote(context: Context) {
        val cards = loadLocalCards(context)
        saveCards(context, cards)
        saveEnhancedServices(context, loadLocalEnhancedServices(context))
        saveRequireFpWhenLocked(context, loadRequireFpWhenLocked(context))
        saveForcedFpServices(context, loadForcedFpServices(context))
        saveWalletHushConfig(context, loadWalletHushConfig(context))
        val dir = getLocalCoversDir(context)
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (file.isFile && file.length() > 0L) {
                pushCoverFileToRemote(file.name, file)
            }
        }
    }

    private fun pushCoverFileToRemote(fileName: String, localFile: File) {
        val service = xposedService ?: return
        try {
            val pfd: ParcelFileDescriptor = service.openRemoteFile(fileName)
            pfd.use { descriptor ->
                ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { remoteOut ->
                    remoteOut.channel.truncate(0)
                    FileInputStream(localFile).use { localIn ->
                        localIn.copyTo(remoteOut)
                    }
                }
            }
            Log.i(TAG, "Synced cover file $fileName (${localFile.length()} bytes)")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to sync cover file $fileName to remote", t)
        }
    }
}

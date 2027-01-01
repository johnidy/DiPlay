package com.shihab.diplay.tv

import android.content.Context
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.compat.Base64Compat
import com.shilapi.xcertplay.orchestration.MfiTarget
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import java.security.MessageDigest

internal enum class VideoPreset(val label: String, val width: Int, val height: Int, val fps: Int) {
    HD_30("1280×720 · 30fps (流畅)", 1280, 720, 30),
    HD_60("1280×720 · 60fps", 1280, 720, 60),
    FHD_30("1920×1080 · 30fps (高清)", 1920, 1080, 30),
    ;

    fun next(): VideoPreset = values()[(ordinal + 1) % values().size]
}

internal data class TvSettings(
    val hotspotMode: WirelessHotspotMode = WirelessHotspotMode.EXISTING_WIFI,
    val wifiSsid: String = "",
    val wifiPassword: String = "",
    val bluetoothAddress: String? = null,
    val bluetoothName: String = "自动发现已配对 iPhone",
    val mfiTarget: MfiTarget = MfiTarget.LOCAL,
    val remoteMfiUrl: String = "",
    val remoteMfiToken: String = "",
    val videoPreset: VideoPreset = VideoPreset.HD_30,
)

internal object TvStorage {
    private const val PREFS_IDENTITY = "diplay_tv_identity"
    private const val PREFS_PAIRINGS = "diplay_tv_pairings"
    private const val PREFS_SETTINGS = "diplay_tv_settings"

    fun loadOrCreateIdentity(context: Context): AirPlayIdentity {
        val prefs = context.getSharedPreferences(PREFS_IDENTITY, Context.MODE_PRIVATE)
        val privB64 = prefs.getString("priv", null)
        val pubB64 = prefs.getString("pub", null)
        val pairingId = prefs.getString("pairing_id", null)
        if (privB64 != null && pubB64 != null && !pairingId.isNullOrBlank()) {
            val loaded = runCatching {
                AirPlayIdentity(
                    privateKey = Base64Compat.decode(privB64),
                    publicKey = Base64Compat.decode(pubB64),
                    pairingId = pairingId,
                )
            }.getOrNull()
            if (loaded != null) return loaded
        }
        val fresh = AirPlayIdentity.generate()
        prefs.edit()
            .putString("priv", Base64Compat.encode(fresh.privateKey))
            .putString("pub", Base64Compat.encode(fresh.publicKey))
            .putString("pairing_id", fresh.pairingId)
            .apply()
        return fresh
    }

    fun deviceId(identity: AirPlayIdentity): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(identity.publicKey).take(6).toByteArray()
        bytes[0] = ((bytes[0].toInt() and 0xfc) or 0x02).toByte()
        return bytes.joinToString(":") { "%02X".format(it.toInt() and 0xff) }
    }

    fun loadPairingStore(context: Context): PairingStore {
        val prefs = context.getSharedPreferences(PREFS_PAIRINGS, Context.MODE_PRIVATE)
        val store = PairingStore { id, key ->
            prefs.edit().putString(id, Base64Compat.encode(key)).apply()
        }
        for ((id, value) in prefs.all) {
            val encoded = value as? String ?: continue
            runCatching { Base64Compat.decode(encoded) }.getOrNull()?.let { key ->
                store.save(id, key)
            }
        }
        return store
    }

    fun loadSettings(context: Context): TvSettings {
        val prefs = context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE)
        val mode = when (prefs.getString("hotspot_mode", null)) {
            WirelessHotspotMode.WIFI_P2P.name -> WirelessHotspotMode.WIFI_P2P
            else -> WirelessHotspotMode.EXISTING_WIFI
        }
        val mfi = when (prefs.getString("mfi_target", null)) {
            MfiTarget.REMOTE.name -> MfiTarget.REMOTE
            MfiTarget.USB_CH341.name -> MfiTarget.USB_CH341
            else -> MfiTarget.LOCAL
        }
        val preset = VideoPreset.values().firstOrNull { it.name == prefs.getString("video_preset", null) }
            ?: VideoPreset.HD_30
        return TvSettings(
            hotspotMode = mode,
            wifiSsid = prefs.getString("wifi_ssid", "").orEmpty(),
            wifiPassword = prefs.getString("wifi_password", "").orEmpty(),
            bluetoothAddress = prefs.getString("bt_address", null)?.takeIf { it.isNotBlank() },
            bluetoothName = prefs.getString("bt_name", null)?.takeIf { it.isNotBlank() }
                ?: "自动发现已配对 iPhone",
            mfiTarget = mfi,
            remoteMfiUrl = prefs.getString("remote_mfi_url", "").orEmpty(),
            remoteMfiToken = prefs.getString("remote_mfi_token", "").orEmpty(),
            videoPreset = preset,
        )
    }

    fun saveSettings(context: Context, settings: TvSettings) {
        context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE).edit()
            .putString("hotspot_mode", settings.hotspotMode.name)
            .putString("wifi_ssid", settings.wifiSsid)
            .putString("wifi_password", settings.wifiPassword)
            .putString("bt_address", settings.bluetoothAddress.orEmpty())
            .putString("bt_name", settings.bluetoothName)
            .putString("mfi_target", settings.mfiTarget.name)
            .putString("remote_mfi_url", settings.remoteMfiUrl)
            .putString("remote_mfi_token", settings.remoteMfiToken)
            .putString("video_preset", settings.videoPreset.name)
            .apply()
    }
}

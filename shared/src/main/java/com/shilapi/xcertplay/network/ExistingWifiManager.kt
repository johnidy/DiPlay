package com.shilapi.xcertplay.network

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Looper
import androidx.annotation.RequiresApi
import com.shilapi.xcertplay.compat.systemServiceCompat
import com.shilapi.xcertplay.orchestration.ConnectionFailureCause
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** Attaches to an existing station network. Never creates an AP, joins Wi-Fi or changes routing. */
class ExistingWifiManager(
    context: Context,
    private val ssid: String,
    private val passphrase: String,
    private val onDiagnostic: (String) -> Unit = {},
    private val onNetworkChanged: () -> Unit = {},
    private val preferredInterface: String? = null,
) : WirelessHotspotManager {
    private val appContext = context.applicationContext
    private val connectivity = appContext.systemServiceCompat(Context.CONNECTIVITY_SERVICE, ConnectivityManager::class.java)
        ?: throw IllegalStateException("ConnectivityManager is unavailable")
    private val wifi = appContext.systemServiceCompat(Context.WIFI_SERVICE, WifiManager::class.java)
        ?: throw IllegalStateException("WifiManager is unavailable")
    private val lock = Any()
    private val invalidated = AtomicBoolean()
    @Volatile private var closed = false
    @Volatile private var started = false
    @Volatile private var host: InetAddress? = null
    @Volatile private var hosts: List<InetAddress> = emptyList()
    private var interfaceIndex = 0
    @Volatile private var interfaceName: String? = null
    private var api21Monitor: Any? = null
    private var legacyReceiver: BroadcastReceiver? = null

    init {
        require(ManualHotspotValidation.error(ssid, passphrase) == null) {
            "Invalid existing Wi-Fi credentials"
        }
    }

    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "ExistingWifiManager.start must not run on the main thread"
        }
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }
        check(!started) { "ExistingWifiManager has already started" }
        if (passphrase.isEmpty()) throw needsPassword("No Existing Wi-Fi password is saved")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ExistingWifiApi21.start(this, timeoutMillis)
        } else {
            startLegacy(timeoutMillis)
        }
    }

    @Suppress("DEPRECATION")
    private fun startLegacy(timeoutMillis: Long): WirelessHotspotInfo {
        val startedAt = System.nanoTime()
        val configured = preferredInterface?.trim()?.takeIf { it.isNotEmpty() }
        while (!closed) {
            val stationInfo = try { wifi.connectionInfo } catch (_: SecurityException) { null }
            val stationIpv4 = legacyIpv4FromInt(stationInfo?.ipAddress ?: 0)
            val iface = if (configured != null) {
                runCatching { NetworkInterface.getByName(configured) }.getOrNull()
            } else {
                findLegacyWifiInterface(stationIpv4)
            }
            val name = iface?.name ?: configured
            val linkAddresses = if (iface != null) Collections.list(iface.inetAddresses) else emptyList()
            val address = if (iface == null) null else wirelessHostAddress(linkAddresses, iface.index)
            if (iface != null && name != null && address != null) {
                val addresses = existingWifiHostAddresses(linkAddresses, iface.index)
                var apBssid: ByteArray? = null
                var networkNameReadable = false
                if (configured == null) {
                    val liveSsid = readableSsid(stationInfo)
                    networkNameReadable = liveSsid != null
                    if (liveSsid != null && liveSsid != ssid) {
                        throw IOException("Configured Wi-Fi does not match the connected network; check Wi-Fi settings and saved details")
                    }
                    apBssid = accessPointAddress(stationInfo?.bssid)
                }
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        val currentIface = runCatching { NetworkInterface.getByName(name) }.getOrNull()
                        val currentAddresses = if (currentIface != null && currentIface.isUp) {
                            Collections.list(currentIface.inetAddresses)
                        } else {
                            emptyList()
                        }
                        if (currentIface == null || !currentAddresses.contains(host) ||
                            existingWifiHostAddresses(currentAddresses, currentIface.index).toSet() != hosts.toSet()
                        ) {
                            invalidate("interface or address changed")
                        }
                    }
                }
                synchronized(lock) {
                    check(!closed) { "ExistingWifiManager is closed" }
                    started = true
                    host = address
                    hosts = addresses
                    interfaceIndex = iface.index
                    interfaceName = name
                    val filter = IntentFilter().apply {
                        addAction(ConnectivityManager.CONNECTIVITY_ACTION)
                        addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
                    }
                    appContext.registerReceiver(receiver, filter)
                    legacyReceiver = receiver
                }
                onDiagnostic("Existing Wi-Fi attached (legacy API ${Build.VERSION.SDK_INT}) iface=$name " +
                    "host=${address.hostAddress} networkNameReadable=$networkNameReadable channel=0 " +
                    "security=unread receiverIdentity=saved" +
                    if (configured != null) " configuredInterface=$configured" else "")
                return WirelessHotspotInfo(
                    ssid,
                    passphrase,
                    Iap2WirelessSecurity.WPA_WPA2,
                    0,
                    null,
                    null,
                    name,
                    address,
                    "Auto",
                    WirelessHotspotBackend.EXISTING_WIFI,
                    hostAddresses = addresses,
                    accessPointBssid = apBssid,
                )
            }
            if ((System.nanoTime() - startedAt) / 1_000_000 >= timeoutMillis) {
                val interfaceMissing = configured != null &&
                    runCatching { NetworkInterface.getByName(configured) }.getOrNull() == null
                throw IOException(
                    if (interfaceMissing) {
                        "Existing Wi-Fi interface $configured was not found; check the interface setting"
                    } else {
                        "Existing Wi-Fi is not connected or has no usable address. Connect both devices to the same Wi-Fi in system settings"
                    },
                )
            }
            Thread.sleep(200)
        }
        throw IOException("Existing Wi-Fi attachment was cancelled")
    }

    private fun legacyIpv4FromInt(ip: Int): InetAddress? {
        if (ip == 0) return null
        val bytes = byteArrayOf(
            (ip and 0xff).toByte(),
            ((ip ushr 8) and 0xff).toByte(),
            ((ip ushr 16) and 0xff).toByte(),
            ((ip ushr 24) and 0xff).toByte(),
        )
        return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
    }

    private fun findLegacyWifiInterface(stationIpv4: InetAddress?): NetworkInterface? {
        val all = runCatching { Collections.list(NetworkInterface.getNetworkInterfaces()) }.getOrDefault(emptyList())
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
        if (stationIpv4 != null) {
            all.firstOrNull { iface -> Collections.list(iface.inetAddresses).any { it == stationIpv4 } }?.let { return it }
        }
        all.firstOrNull { it.name.startsWith("wlan") && Collections.list(it.inetAddresses).any { addr -> addr is Inet4Address } }
            ?.let { return it }
        return all.firstOrNull { it.name.startsWith("wlan") }
    }

    // An iPhone told to use an open network never opens the AirPlay connection, while the same router
    // with WPA2 connects within seconds (#1232), so retrying cannot help.
    internal fun needsPassword(detail: String) = WirelessStartupException(
        WirelessStartupFailure.HOTSPOT_CONFIGURATION,
        "$detail; iPhones start wireless CarPlay only on a network with a password",
        ConnectionFailureCause.EXISTING_WIFI_NEEDS_PASSWORD,
    )

    internal fun readableSsid(info: WifiInfo?): String? = info?.ssid?.removeSurrounding("\"")
        ?.takeUnless { it == WifiManager.UNKNOWN_SSID || it.isEmpty() }

    internal fun accessPointAddress(text: String?): ByteArray? {
        if (text == null || !text.matches(Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}"))) return null
        val bytes = text.split(':').map { it.toInt(16).toByte() }.toByteArray()
        if (bytes.all { it == 0.toByte() } || bytes[0].toInt() and 1 != 0 ||
            text.equals("02:00:00:00:00:00", ignoreCase = true)) return null
        return bytes
    }

    internal fun invalidate(reason: String) {
        if (!closed && invalidated.compareAndSet(false, true)) {
            onDiagnostic("Existing Wi-Fi $reason; restarting wireless session")
            onNetworkChanged()
        }
    }

    override fun connectionDiagnosticSnapshot(): String =
        "existingWifiLink=${if (closed || invalidated.get()) "lost" else "attached"}"

    override fun close() {
        synchronized(lock) {
            closed = true
            legacyReceiver?.let { receiver ->
                runCatching { appContext.unregisterReceiver(receiver) }
                legacyReceiver = null
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                api21Monitor?.let { monitor ->
                    ExistingWifiApi21.unregister(connectivity, monitor)
                    api21Monitor = null
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.LOLLIPOP)
    private object ExistingWifiApi21 {
        class Monitor(
            private val owner: ExistingWifiManager,
            val selected: Network?,
            val callback: ConnectivityManager.NetworkCallback,
        )

        fun start(owner: ExistingWifiManager, timeoutMillis: Long): WirelessHotspotInfo {
            val startedAt = System.nanoTime()
            val configured = owner.preferredInterface?.trim()?.takeIf { it.isNotEmpty() }
            while (!owner.closed) {
                val network: Network? = if (configured != null) {
                    owner.connectivity.allNetworks.firstOrNull {
                        owner.connectivity.getLinkProperties(it)?.interfaceName == configured
                    }
                } else {
                    val networks = owner.connectivity.allNetworks.filter { candidate ->
                        owner.connectivity.getNetworkCapabilities(candidate)?.let {
                            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                                !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        } == true
                    }
                    if (networks.size > 1) {
                        throw IOException("Multiple Wi-Fi networks are active; keep one existing Wi-Fi connection")
                    }
                    networks.singleOrNull()
                }
                val properties = network?.let(owner.connectivity::getLinkProperties)
                val name = properties?.interfaceName ?: configured
                val iface = name?.let { runCatching { NetworkInterface.getByName(it) }.getOrNull() }
                val linkAddresses: List<InetAddress> = when {
                    properties != null -> properties.linkAddresses.map { it.address }
                    iface != null -> Collections.list(iface.inetAddresses)
                    else -> emptyList()
                }
                val address = if (iface == null) null else wirelessHostAddress(linkAddresses, iface.index)
                if (iface != null && name != null && address != null) {
                    val addresses = existingWifiHostAddresses(linkAddresses, iface.index)
                    var frequency: Int? = null
                    var channel = 0
                    var apBssid: ByteArray? = null
                    var networkNameReadable = false
                    var observedSecurity = "unread"
                    if (configured == null) {
                        val capabilities = owner.connectivity.getNetworkCapabilities(network)
                        val networkInfo = if (Build.VERSION.SDK_INT >= 31) capabilities?.transportInfo as? WifiInfo else null
                        @Suppress("DEPRECATION")
                        val stationInfo = try { owner.wifi.connectionInfo } catch (_: SecurityException) { null }
                        val info = listOfNotNull(networkInfo, stationInfo).firstOrNull { owner.readableSsid(it) != null }
                            ?: networkInfo ?: stationInfo
                        val liveSsid = owner.readableSsid(info)
                        networkNameReadable = liveSsid != null
                        if (liveSsid != null && liveSsid != owner.ssid) {
                            throw IOException("Configured Wi-Fi does not match the connected network; check Wi-Fi settings and saved details")
                        }
                        frequency = info?.frequency?.takeIf { it > 0 }
                        channel = frequency?.let(::wifiFrequencyMhzToChannel) ?: 0
                        apBssid = owner.accessPointAddress(info?.bssid)
                        if (Build.VERSION.SDK_INT >= 31 && info != null) {
                            observedSecurity = when (info.currentSecurityType) {
                                WifiInfo.SECURITY_TYPE_OPEN -> throw owner.needsPassword("Existing Wi-Fi is open")
                                WifiInfo.SECURITY_TYPE_PSK -> "PSK"
                                WifiInfo.SECURITY_TYPE_SAE -> "SAE"
                                WifiInfo.SECURITY_TYPE_UNKNOWN -> "UNKNOWN"
                                else -> throw IOException("Existing Wi-Fi requires a WPA2-Personal network")
                            }
                        }
                    }
                    val callback = object : ConnectivityManager.NetworkCallback() {
                        override fun onLost(lostNetwork: Network) {
                            if (lostNetwork == network) owner.invalidate("network lost")
                        }

                        override fun onLinkPropertiesChanged(changedNetwork: Network, props: LinkProperties) {
                            val tracked = changedNetwork == network ||
                                (network == null && props.interfaceName == owner.interfaceName)
                            if (tracked && !sameLink(owner, props)) owner.invalidate("interface or address changed")
                        }
                    }
                    synchronized(owner.lock) {
                        check(!owner.closed) { "ExistingWifiManager is closed" }
                        owner.started = true
                        owner.host = address
                        owner.hosts = addresses
                        owner.interfaceIndex = iface.index
                        owner.interfaceName = name
                        val request = requestWithoutDefaultCapabilities()
                        if (configured == null) request.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        owner.connectivity.registerNetworkCallback(
                            request.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback)
                        owner.api21Monitor = Monitor(owner, network, callback)
                    }
                    val current = if (network == null) null else owner.connectivity.getLinkProperties(network)
                    if ((current != null && !sameLink(owner, current)) || owner.invalidated.get()) {
                        throw IOException("Existing Wi-Fi changed during startup; connect again")
                    }
                    owner.onDiagnostic("Existing Wi-Fi attached iface=$name host=${address.hostAddress} " +
                        "networkNameReadable=$networkNameReadable channel=$channel security=$observedSecurity " +
                        "receiverIdentity=saved" + if (configured != null) " configuredInterface=$configured" else "")
                    return WirelessHotspotInfo(owner.ssid, owner.passphrase, Iap2WirelessSecurity.WPA_WPA2, channel, frequency,
                        null, name, address, when {
                            frequency == null -> "Auto"
                            frequency < 2500 -> "2.4 GHz"
                            frequency < 5955 -> "5 GHz"
                            else -> "6 GHz"
                        }, WirelessHotspotBackend.EXISTING_WIFI, hostAddresses = addresses, accessPointBssid = apBssid)
                }
                if ((System.nanoTime() - startedAt) / 1_000_000 >= timeoutMillis) {
                    val interfaceMissing = configured != null &&
                        runCatching { NetworkInterface.getByName(configured) }.getOrNull() == null
                    throw IOException(
                        if (interfaceMissing) {
                            "Existing Wi-Fi interface $configured was not found; check the interface setting"
                        } else {
                            "Existing Wi-Fi is not connected or has no usable address. Connect both devices to the same Wi-Fi in system settings"
                        },
                    )
                }
                Thread.sleep(200)
            }
            throw IOException("Existing Wi-Fi attachment was cancelled")
        }

        private fun sameLink(owner: ExistingWifiManager, properties: LinkProperties): Boolean =
            properties.interfaceName == owner.interfaceName && properties.linkAddresses.any { it.address == owner.host } &&
                existingWifiHostAddresses(properties.linkAddresses.map { it.address }, owner.interfaceIndex).toSet() == owner.hosts.toSet()

        fun unregister(connectivity: ConnectivityManager, monitor: Any) {
            connectivity.unregisterNetworkCallback((monitor as Monitor).callback)
        }

        // NetworkRequest.Builder.clearCapabilities needs API 30; before that, drop the defaults one by one.
        private fun requestWithoutDefaultCapabilities(): NetworkRequest.Builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                NetworkRequest.Builder().clearCapabilities()
            } else {
                NetworkRequest.Builder()
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
            }
    }
}

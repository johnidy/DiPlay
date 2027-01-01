package com.shilapi.xcertplay.compat

import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Resolves a system service on all API levels.
 * API 23+ uses [Context.getSystemService] with the class overload; earlier releases use the
 * string name so KitKat/Lollipop devices do not hit [NoSuchMethodError].
 */
@Suppress("UNCHECKED_CAST")
fun <T> Context.systemServiceCompat(serviceName: String, serviceClass: Class<T>): T? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        getSystemService(serviceClass)
    } else {
        getSystemService(serviceName) as? T
    }

/** Runtime permissions exist from API 23; earlier releases grant manifest permissions at install time. */
fun Context.hasPermissionCompat(permission: String): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }

/** [Context.getNoBackupFilesDir] was added in API 21; earlier releases store private files in [Context.getFilesDir]. */
fun Context.noBackupFilesDirCompat(): File =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) noBackupFilesDir else filesDir

/**
 * Wildcard bind socket address for UDP/TCP listeners.
 * Android 4.4 (API 19) `IoBridge.bind` rejects explicit `InetAddress.getByName("::")` with
 * "Can't bind to a link-local address without a scope id: /::", while `InetSocketAddress(port)`
 * binds cleanly on all API levels.
 */
fun wildcardSocketAddressCompat(port: Int = 0): InetSocketAddress =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        InetSocketAddress(InetAddress.getByName("::"), port)
    } else {
        InetSocketAddress(port)
    }

/** Wildcard address for `ServerSocket(port, backlog, bindAddr)`, null on API < 21 to avoid KitKat's `/::` bug. */
fun wildcardBindAddressCompat(): InetAddress? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        InetAddress.getByName("::")
    } else {
        null
    }

/** Releases the channel on API 27+. Earlier releases have no close call and free it when collected. */
fun WifiP2pManager.Channel.closeCompat() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) close()
}

/** [LocationManager.isLocationEnabled] needs API 28; before that a location provider must be on. */
fun LocationManager.isLocationEnabledCompat(): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        isLocationEnabled
    } else {
        isProviderEnabled(LocationManager.GPS_PROVIDER) || isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }

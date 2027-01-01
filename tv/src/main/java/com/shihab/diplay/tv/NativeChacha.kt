package com.shihab.diplay.tv

import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayCrypto

/**
 * Installs the native C RFC 8439 ChaCha20-Poly1305 accelerator on Android 4.4 (Dalvik),
 * where the platform has no ChaCha20-Poly1305 Cipher and pure-Java BouncyCastle decrypts
 * video frames ~200x slower.
 */
internal object NativeChacha : AirPlayCrypto.NativeChachaProvider {
    private const val TAG = "DiPlayTV"

    override val name: String = "NativeChaCha20"

    @Volatile
    private var loaded = false

    fun install() {
        if (loaded) return
        try {
            System.loadLibrary("diplay_tv_chacha")
            // Quick self-test against RFC 8439 Section 2.8.2 before registering.
            if (selfTest()) {
                loaded = true
                AirPlayCrypto.nativeChachaProvider = this
                Log.i(TAG, "Native ChaCha20-Poly1305 JNI accelerator enabled")
            } else {
                Log.w(TAG, "Native ChaCha20-Poly1305 self-test failed; keeping BouncyCastle fallback")
            }
        } catch (error: Throwable) {
            Log.w(TAG, "Native ChaCha20-Poly1305 unavailable; keeping BouncyCastle fallback", error)
        }
    }

    override fun seal(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray = nativeSeal(key, nonce, plaintext, aad)

    override fun open(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray = nativeOpen(key, nonce, ciphertextAndTag, aad)

    private fun selfTest(): Boolean {
        val key = ByteArray(32) { (0x80 + it).toByte() }
        val nonce = byteArrayOf(0x07, 0x00, 0x00, 0x00, 0x40, 0x41, 0x42, 0x43, 0x44, 0x45, 0x46, 0x47)
        val aad = byteArrayOf(0x50, 0x51, 0x52, 0x53, 0xc0.toByte(), 0xc1.toByte(), 0xc2.toByte(), 0xc3.toByte(), 0xc4.toByte(), 0xc5.toByte(), 0xc6.toByte(), 0xc7.toByte())
        val pt = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.".toByteArray(Charsets.US_ASCII)
        val sealed = nativeSeal(key, nonce, pt, aad)
        val expectedTag = byteArrayOf(
            0x1a, 0xe1.toByte(), 0x0b, 0x59, 0x4f, 0x09, 0xe2.toByte(), 0x6a,
            0x7e, 0x90.toByte(), 0x2e, 0xcb.toByte(), 0xd0.toByte(), 0x60, 0x06, 0x91.toByte(),
        )
        if (sealed.size != pt.size + 16) return false
        for (i in 0 until 16) {
            if (sealed[pt.size + i] != expectedTag[i]) return false
        }
        val opened = nativeOpen(key, nonce, sealed, aad)
        return opened.contentEquals(pt)
    }

    @JvmStatic
    private external fun nativeSeal(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray

    @JvmStatic
    private external fun nativeOpen(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray
}

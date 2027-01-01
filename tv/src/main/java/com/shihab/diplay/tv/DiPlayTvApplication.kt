package com.shihab.diplay.tv

import androidx.multidex.MultiDexApplication

/** Installs MultiDex and the native ChaCha20 accelerator on Android 4.4 (Dalvik) before :shared starts. */
class DiPlayTvApplication : MultiDexApplication() {
    override fun onCreate() {
        super.onCreate()
        NativeChacha.install()
    }
}

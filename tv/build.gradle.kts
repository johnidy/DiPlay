import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import com.android.build.api.instrumentation.InstrumentationScope
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

plugins {
    alias(libs.plugins.android.application)
}

// Local-only MFi assets: explicit DIPLAY_AUTH_ASSETS_DIR takes priority,
// falling back to <repo-root>/offline-mfi when present locally (ignored by .gitignore).
val localMfiSourceDir = (
    providers.environmentVariable("DIPLAY_AUTH_ASSETS_DIR").orNull?.let { file(it).resolve("offline-mfi") }
        ?: rootProject.layout.projectDirectory.dir("offline-mfi").asFile
).canonicalFile
val hasLocalMfiFiles = listOf("identity.pk8", "certificate.p7b").all { name ->
    localMfiSourceDir.resolve(name).let { it.isFile && it.length() > 0 }
}

val stagedMfiAssetsDir = layout.buildDirectory.dir("generated/mfiAssets")
val stageLocalMfiAssets by tasks.registering(Sync::class) {
    into(stagedMfiAssetsDir.map { it.dir("offline-mfi") })
    if (hasLocalMfiFiles) {
        from(localMfiSourceDir) {
            include("identity.pk8", "certificate.p7b")
        }
    }
}

android {
    namespace = "com.shihab.diplay.tv"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.shihab.diplay.tv"
        minSdk = 19
        targetSdk = 34
        versionCode = 1
        versionName = "0.2.23-tv"
        multiDexEnabled = true
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        }
    }

    ndkVersion = "28.2.13676358"
    // diplay_tv_chacha.c uses only API-3 C symbols (malloc/free/memcpy/memset) and --hash-style=both
    // so the resulting shared library loads cleanly on Android 4.4 (API 19).
    experimentalProperties["android.ndk.suppressMinSdkVersionError"] = 21
    externalNativeBuild {
        ndkBuild {
            path = file("src/main/jni/Android.mk")
        }
    }

    sourceSets.named("main") {
        assets.directories.add(stagedMfiAssetsDir.get().asFile.path)
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        isCoreLibraryDesugaringEnabled = true
    }

    packaging {
        jniLibs {
            // :shared builds native libraries with APP_PLATFORM=android-24 for head units.
            // None of these three libraries are required for wireless CarPlay on Android 4.4 TVs.
            excludes += setOf(
                "**/libxcertplay_i2c.so",
                "**/liblocal_hotspot_radio.so",
                "**/libspeex_echo.so",
            )
        }
    }
}

tasks.named("preBuild") {
    dependsOn(stageLocalMfiAssets)
}

abstract class JmDnsKitKatSocketTransform : AsmClassVisitorFactory<InstrumentationParameters.None> {
    override fun createClassVisitor(classContext: ClassContext, nextClassVisitor: ClassVisitor): ClassVisitor =
        object : ClassVisitor(instrumentationContext.apiVersion.get(), nextClassVisitor) {
            override fun visitMethod(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor {
                val mv = super.visitMethod(access, name, descriptor, signature, exceptions)
                if (name != "openMulticastSocket") return mv
                return object : MethodVisitor(api, mv) {
                    override fun visitTypeInsn(opcode: Int, type: String?) {
                        if (opcode == Opcodes.NEW && type == "java/net/MulticastSocket") {
                            super.visitTypeInsn(opcode, "com/shihab/diplay/tv/KitKatMulticastSocket")
                        } else {
                            super.visitTypeInsn(opcode, type)
                        }
                    }

                    override fun visitMethodInsn(
                        opcode: Int,
                        owner: String?,
                        methodName: String?,
                        methodDescriptor: String?,
                        isInterface: Boolean,
                    ) {
                        if (
                            opcode == Opcodes.INVOKESPECIAL &&
                            owner == "java/net/MulticastSocket" &&
                            methodName == "<init>" &&
                            methodDescriptor == "(Ljava/net/SocketAddress;)V"
                        ) {
                            super.visitMethodInsn(
                                opcode,
                                "com/shihab/diplay/tv/KitKatMulticastSocket",
                                methodName,
                                methodDescriptor,
                                isInterface,
                            )
                        } else {
                            super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterface)
                        }
                    }
                }
            }
        }

    override fun isInstrumentable(classData: ClassData): Boolean =
        classData.className == "javax.jmdns.impl.JmDNSImpl"
}

androidComponents {
    onVariants { variant ->
        variant.instrumentation.transformClassesWith(
            JmDnsKitKatSocketTransform::class.java,
            InstrumentationScope.ALL,
        ) {}
    }
}

dependencies {
    implementation(project(":shared")) {
        exclude(group = "androidx.car.app")
    }
    implementation("androidx.multidex:multidex:2.0.1")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}

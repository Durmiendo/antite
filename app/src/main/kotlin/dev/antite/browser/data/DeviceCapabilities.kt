package dev.antite.browser.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import dev.antite.browser.lang.catching
import dev.antite.keys.KeyCore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

internal enum class Capability { Lock, Dump, Wipe, Protect, Keystore, Tee, StrongBox, Aes, KeyPages, Arenas }
internal enum class CheckResult { Passed, Failed, Unknown, Absent, Declared, Active, Inactive, Hardware, Software, Cleanup }

internal object DeviceCapabilities {
    private const val STORE = "AndroidKeyStore"
    private const val ALIAS = "dev.antite.diagnostics.test.v1."
    private enum class Level { Tee, StrongBox, Software, Hardware, Unknown, Failed, Cleanup }

    @Synchronized
    fun check(context: Context): Map<Capability, CheckResult> {
        val result = mutableMapOf(Capability.Arenas to CheckResult.Inactive)
        try {
            result.putAll(memory(KeyCore.probeMemory()))
            result[Capability.KeyPages] = if (KeyCore.memoryLocked()) CheckResult.Active else CheckResult.Failed
            result[Capability.Aes] = if (KeyCore.aesHardware()) CheckResult.Passed else CheckResult.Absent
        } catch (_: LinkageError) {
            result[Capability.KeyPages] = CheckResult.Unknown
        }
        val normal = key(false)
        result[Capability.Keystore] = when (normal) {
            Level.Failed -> CheckResult.Failed
            Level.Cleanup -> CheckResult.Cleanup
            Level.Software -> CheckResult.Software
            Level.Hardware, Level.StrongBox, Level.Tee -> CheckResult.Hardware
            Level.Unknown -> CheckResult.Passed
        }
        result[Capability.Tee] = if (normal == Level.Tee) CheckResult.Passed else CheckResult.Unknown
        val advertised = context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        result[Capability.StrongBox] = if (!advertised) CheckResult.Absent else when (key(true)) {
            Level.StrongBox -> CheckResult.Passed
            Level.Cleanup -> CheckResult.Cleanup
            Level.Unknown, Level.Hardware -> CheckResult.Declared
            else -> CheckResult.Failed
        }
        return result
    }

    fun memory(mask: Int): Map<Capability, CheckResult> =
        listOf(Capability.Lock, Capability.Dump, Capability.Wipe, Capability.Protect).mapIndexed { index, capability ->
            capability to when {
                mask < 0 -> CheckResult.Unknown
                mask and (1 shl index) != 0 -> CheckResult.Passed
                else -> CheckResult.Failed
            }
        }.toMap()

    private fun key(strong: Boolean): Level {
        val alias = ALIAS + if (strong) "strongbox" else "default"
        val store = catching { KeyStore.getInstance(STORE).apply { load(null) } }.getOrNull() ?: return Level.Failed
        var removed: Boolean
        val result = try {
            catching {
                val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).run {
                    init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256).setIsStrongBoxBacked(strong).build())
                    generateKey()
                }
                val sample = byteArrayOf(3, 1, 4)
                val enc = Cipher.getInstance("AES/GCM/NoPadding")
                enc.init(Cipher.ENCRYPT_MODE, key)
                val box = enc.doFinal(sample)
                val dec = Cipher.getInstance("AES/GCM/NoPadding")
                dec.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, enc.iv))
                check(dec.doFinal(box).contentEquals(sample))
                catching {
                    val info = SecretKeyFactory.getInstance(key.algorithm, STORE).getKeySpec(key, KeyInfo::class.java) as KeyInfo
                    level(info)
                }.getOrDefault(Level.Unknown)
            }.getOrDefault(Level.Failed)
        } finally {
            removed = catching {
                store.deleteEntry(alias)
                !store.containsAlias(alias)
            }.getOrDefault(false)
        }
        return if (removed) result else Level.Cleanup
    }

    @Suppress("DEPRECATION")
    private fun level(info: KeyInfo): Level {
        if (Build.VERSION.SDK_INT < 31) return if (info.isInsideSecureHardware) Level.Hardware else Level.Software
        return when (info.securityLevel) {
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> Level.Tee
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> Level.StrongBox
            KeyProperties.SECURITY_LEVEL_SOFTWARE -> Level.Software
            else -> Level.Unknown
        }
    }
}

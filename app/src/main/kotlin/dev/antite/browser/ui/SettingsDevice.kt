package dev.antite.browser.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.antite.browser.Browser
import dev.antite.browser.data.Capability
import dev.antite.browser.data.CheckResult
import dev.antite.browser.data.DeviceCapabilities
import dev.antite.browser.l10n.T
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val Capability.label get() = when (this) {
    Capability.Lock -> T.deviceLock
    Capability.Dump -> T.deviceDump
    Capability.Wipe -> T.deviceWipe
    Capability.Protect -> T.deviceProtect
    Capability.Keystore -> T.deviceKeystore
    Capability.Tee -> T.deviceTee
    Capability.StrongBox -> T.deviceStrong
    Capability.Aes -> T.deviceAes
    Capability.KeyPages -> T.deviceKeyPages
    Capability.Arenas -> T.deviceArenas
}

private val Capability.explanation get() = when (this) {
    Capability.Lock -> T.deviceLockInfo
    Capability.Dump -> T.deviceDumpInfo
    Capability.Wipe -> T.deviceWipeInfo
    Capability.Protect -> T.deviceProtectInfo
    Capability.Keystore -> T.deviceKeystoreInfo
    Capability.Tee -> T.deviceTeeInfo
    Capability.StrongBox -> T.deviceStrongInfo
    Capability.Aes -> T.deviceAesInfo
    Capability.KeyPages -> T.deviceKeyPagesInfo
    Capability.Arenas -> T.deviceArenasInfo
}

private val CheckResult.label get() = when (this) {
    CheckResult.Passed -> T.devicePassed
    CheckResult.Failed -> T.deviceFailed
    CheckResult.Unknown -> T.deviceUnknown
    CheckResult.Absent -> T.deviceAbsent
    CheckResult.Declared -> T.deviceDeclared
    CheckResult.Active -> T.deviceActive
    CheckResult.Inactive -> T.deviceInactive
    CheckResult.Hardware -> T.deviceHardware
    CheckResult.Software -> T.deviceSoftware
    CheckResult.Cleanup -> T.deviceCleanup
}

@Composable
internal fun DevicePage(b: Browser, nav: Nav) {
    val context = b.activity.applicationContext
    var round by remember { mutableIntStateOf(0) }
    val results by produceState<Map<Capability, CheckResult>?>(null, round) {
        value = null
        value = withContext(Dispatchers.IO) { DeviceCapabilities.check(context) }
    }
    Screen(b, nav, T.deviceTitle) {
        note(T.deviceIntro)
        for (capability in Capability.entries) {
            when (capability) {
                Capability.Lock -> section(T.deviceMemory)
                Capability.Keystore -> section(T.deviceKeys)
                Capability.KeyPages -> section(T.deviceUsage)
                else -> Unit
            }
            item(key = capability.name) {
                var expanded by remember { mutableStateOf(false) }
                val status = results?.let { it[capability] ?: CheckResult.Unknown }
                SettingRow(capability.label, status?.label ?: T.updatesChecking, onClick = { expanded = !expanded })
                if (expanded) InfoCard(capability.explanation)
            }
        }
        if (results != null) action(T.deviceAgain, null, "deviceAgain") { round++ }
    }
}

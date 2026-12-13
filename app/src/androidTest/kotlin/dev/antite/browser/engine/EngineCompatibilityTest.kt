package dev.antite.browser.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class EngineCompatibilityTest {
    @get:Rule
    val tmp = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    @Test
    fun signedIndexAndEngineInstallUseTheAndroidRuntime() {
        val abi = "x86_64"
        val version = "1.0"
        val adapter = zip("engine.json" to """{"type":"gecko","api":4,"version":"$version"}""".toByteArray())
        val elf = ByteArray(64).apply {
            byteArrayOf(0x7f, 0x45, 0x4c, 0x46, 2, 1).copyInto(this)
            this[18] = 62
        }
        val aar = zip("jni/$abi/libxul.so" to elf, "assets/omni.ja" to byteArrayOf(1, 2, 3))
        val downloads = mapOf("https://example.com/adapter.zip" to adapter, "https://example.com/gecko.aar" to aar)
        val json = """{"format":1,"serial":1,"expires":86400,"engines":[{
            "id":"gecko-release","type":"gecko","api":4,"version":"$version","minShell":17,
            "adapter":${artifact("adapter.zip", adapter)},"upstream":{"$abi":${artifact("gecko.aar", aar)}}
        }]}""".toByteArray()
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update(json)
            sign()
        }

        val indexBytes = json.inputStream().use { EngineUpdates.readLimited(it, 4096) }
        val signatureBytes = signature.inputStream().use { EngineUpdates.readLimited(it, 1024) }
        val index = EngineIndex.verify(indexBytes, signatureBytes, keys.public, lastSerial = 0, now = 1)
        val entry = checkNotNull(index.choose(abi, api = 4, shellVersion = 17))
        val installed = EngineInstaller(tmp.root, Fetcher { downloads.getValue(it).inputStream() }).install(entry, abi) { _, _ -> }

        assertTrue(File(installed, EngineStore.READY).isFile)
        assertArrayEquals(elf, File(installed, "lib/libxul.so").readBytes())
    }

    @Test
    fun betaSwitchesBetweenBothOfficialSources() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = app.getSharedPreferences("source-switch-test", android.content.Context.MODE_PRIVATE)
        val context = object : android.content.ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) = prefs
        }
        try {
            val sources = Sources.enabled(context).filter { it.builtin }
            assumeTrue(sources.size == 2)
            val (beta, stable) = sources
            assertTrue(beta.url.endsWith("/beta/engines.json"))
            assertTrue(stable.url.endsWith("/main/engines.json"))
            assertEquals(beta.id, Sources.updateSource(context).id)
            Sources.setUpdateSource(context, stable.id)
            assertEquals(stable.id, Sources.updateSource(context).id)
            Sources.setUpdateSource(context, beta.id)
            assertEquals(beta.id, Sources.updateSource(context).id)
        } finally {
            prefs.edit().clear().commit()
        }
    }

    private fun artifact(name: String, data: ByteArray): String {
        val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        return """{"url":["https://example.com/$name"],"size":${data.size},"sha256":"$sha"}"""
    }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}

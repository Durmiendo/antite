package dev.antite.engine.gecko

import android.content.Context
import android.util.Log
import dev.antite.engine.EngineSettings
import org.mozilla.geckoview.GeckoPreferenceController
import org.mozilla.geckoview.GeckoPreferenceController.SetGeckoPreference
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal object GeckoConfig {
    fun prepare(context: Context, settings: EngineSettings): String {
        val config = File(context.filesDir, "gecko-config.yaml")
        val text = GeckoPreferences.config(settings)
        if (!config.exists() || config.readText() != text) {
            val tmp = File(config.path + ".tmp")
            tmp.writeText(text)
            Files.move(tmp.toPath(), config.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        return config.path
    }

    fun apply(settings: EngineSettings) {
        val branch = GeckoPreferenceController.PREF_BRANCH_USER
        val prefs = GeckoPreferences.values(settings).map { (key, value) ->
            when (value) {
                is Boolean -> SetGeckoPreference.setBoolPref(key, value, branch)
                is Int -> SetGeckoPreference.setIntPref(key, value, branch)
                is String -> SetGeckoPreference.setStringPref(key, value, branch)
                else -> error("Unsupported preference $key")
            }
        }
        GeckoPreferenceController.setGeckoPrefs(prefs).accept({ results ->
            results?.forEach { (key, applied) ->
                if (!applied) Log.w("Antite", "Gecko rejected preference $key")
            }
        }, { Log.w("Antite", "Gecko preference update failed", it) })
    }
}

package dev.antite.engine.gecko

import android.content.Context
import dev.antite.engine.BackgroundService
import dev.antite.engine.ConfiguredEngineFactory
import dev.antite.engine.Engine
import dev.antite.engine.EngineSettings

class GeckoEngineFactory : ConfiguredEngineFactory {
    override fun create(context: Context): Engine = create(context) { services ->
        EngineSettings(disabledServices = services.filterNot { it.defaultEnabled }.map { it.id }.toSet())
    }

    override fun create(context: Context, settings: (List<BackgroundService>) -> EngineSettings): Engine =
        GeckoEngine.create(context, settings)
}

package org.mozilla.geckoview

import org.mozilla.gecko.util.GeckoBundle

internal fun GeckoSession.queryImage(message: GeckoBundle): GeckoResult<GeckoBundle> =
    getEventDispatcher().queryBundle("Antite:Image", message)

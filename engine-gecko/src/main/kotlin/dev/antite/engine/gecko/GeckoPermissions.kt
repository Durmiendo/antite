package dev.antite.engine.gecko

import dev.antite.engine.SitePermission
import org.mozilla.geckoview.GeckoSession.PermissionDelegate

internal fun sitePermission(type: Int): SitePermission? = when (type) {
    PermissionDelegate.PERMISSION_GEOLOCATION -> SitePermission.LOCATION
    PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> SitePermission.NOTIFICATIONS
    PermissionDelegate.PERMISSION_PERSISTENT_STORAGE -> SitePermission.PERSISTENT_STORAGE
    PermissionDelegate.PERMISSION_XR -> SitePermission.XR
    PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE -> SitePermission.AUTOPLAY_AUDIBLE
    PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE -> SitePermission.AUTOPLAY_INAUDIBLE
    PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS -> SitePermission.DRM
    PermissionDelegate.PERMISSION_LOCAL_NETWORK_ACCESS -> SitePermission.LOCAL_NETWORK
    PermissionDelegate.PERMISSION_LOCAL_DEVICE_ACCESS -> SitePermission.LOCAL_DEVICE
    PermissionDelegate.PERMISSION_TRACKING -> SitePermission.TRACKING_EXCEPTION
    PermissionDelegate.PERMISSION_STORAGE_ACCESS -> SitePermission.STORAGE_ACCESS
    else -> null
}

internal fun geckoTypes(p: SitePermission): List<String> = when (p) {
    SitePermission.LOCATION -> listOf("geolocation")
    SitePermission.NOTIFICATIONS -> listOf("desktop-notification")
    SitePermission.PERSISTENT_STORAGE -> listOf("persistent-storage")
    SitePermission.XR -> listOf("xr")
    SitePermission.AUTOPLAY_AUDIBLE -> listOf("autoplay-media-audible")
    SitePermission.AUTOPLAY_INAUDIBLE -> listOf("autoplay-media-inaudible")
    SitePermission.DRM -> listOf("media-key-system-access")
    SitePermission.LOCAL_NETWORK -> listOf("local-network")
    SitePermission.LOCAL_DEVICE -> listOf("loopback-network")
    SitePermission.TRACKING_EXCEPTION -> listOf("trackingprotection")
    SitePermission.STORAGE_ACCESS -> emptyList()
}

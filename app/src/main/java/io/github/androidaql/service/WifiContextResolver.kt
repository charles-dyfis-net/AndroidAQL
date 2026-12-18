package io.github.androidaql.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.SystemClock
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.storage.KnownPlace
import io.github.androidaql.storage.MetadataDatabase

/**
 * Tracks active Wi-Fi network identity via `ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO)`,
 * resolves Saved Wi-Fi Place matches and OS redaction state, and manages dev/manual overrides.
 */
internal class WifiContextResolver(
    private val context: Context,
    private val mainHandler: Handler,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        val metadataDb: MetadataDatabase
        fun hasLocationForegroundCapability(): Boolean
        fun hasBoundUiClients(): Boolean
        fun isDemoOrScreenshotMode(): Boolean
        fun onWifiNetworkChanged()
    }

    private val connectivityManager: ConnectivityManager? =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private val activeWifiNetworks = LinkedHashMap<Network, AqlCollectorService.WifiNetworkIdentity>()
    private var cachedWifiContext: AqlCollectorService.ResolvedWifiContext? = null
    private var lastWifiContextResolvedElapsedMs: Long = 0L

    var rawWifiSsid: String? = null
        private set
    var currentWifiBssid: String? = null
        private set
    var fakeWifiSsidOverride: String? = ServicePreferences.getFakeWifiSsidOverride(context)
        private set
    var manualKnownPlaceOverrideId: Int = 0
        private set

    @Volatile
    var encounteredBackgroundWifiRestriction: Boolean = false
        private set

    fun hasRegisteredCallback(): Boolean = wifiNetworkCallback != null

    fun invalidateCache() {
        cachedWifiContext = null
    }

    fun clearBackgroundWifiRestriction() {
        encounteredBackgroundWifiRestriction = false
    }

    fun markBackgroundWifiRestrictionForTesting() {
        encounteredBackgroundWifiRestriction = true
    }

    fun consumeEncounteredBackgroundWifiRestriction(): Boolean {
        val encountered = encounteredBackgroundWifiRestriction
        encounteredBackgroundWifiRestriction = false
        return encountered
    }

    fun setRawWifiSsidIfBlank(ssid: String) {
        if (rawWifiSsid.isNullOrBlank()) {
            rawWifiSsid = ssid
        }
    }

    fun setFakeWifiSsidOverride(ssid: String?): String? {
        val normalized = ssid?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals("clear", ignoreCase = true) && !it.equals("none", ignoreCase = true)
        }
        fakeWifiSsidOverride = normalized
        ServicePreferences.setFakeWifiSsidOverride(context, normalized)
        return normalized
    }

    fun setManualKnownPlaceOverride(knownPlaceId: Int) {
        manualKnownPlaceOverrideId = knownPlaceId
    }

    fun isManualKnownPlaceOverrideActive(): Boolean = manualKnownPlaceOverrideId > 0

    fun effectiveWifiSsid(): String? = when {
        !rawWifiSsid.isNullOrBlank() -> fakeWifiSsidOverride ?: rawWifiSsid
        manualKnownPlaceOverrideId > 0 && !fakeWifiSsidOverride.isNullOrBlank() -> fakeWifiSsidOverride
        else -> null
    }

    fun resolveMatchedKnownPlace(knownPlaces: List<KnownPlace> = callbacks.metadataDb.getKnownPlaces()): KnownPlace? {
        if (manualKnownPlaceOverrideId > 0) {
            return knownPlaces.firstOrNull { it.id == manualKnownPlaceOverrideId }
        }
        val effSsid = effectiveWifiSsid()
        return callbacks.metadataDb.matchKnownPlaceByWifi(effSsid, currentWifiBssid, knownPlaces)
            ?: if (effSsid != rawWifiSsid) {
                callbacks.metadataDb.matchKnownPlaceByWifi(rawWifiSsid, currentWifiBssid, knownPlaces)
            } else {
                null
            }
    }

    fun ensureRegisteredAndReRegisterIfNeeded(reRegisterWifiCallback: Boolean) {
        if (reRegisterWifiCallback &&
            AqlCollectorService.hasFineLocationPermission(context) &&
            (wifiNetworkCallback == null ||
                ((activeWifiNetworks.isNotEmpty() || isActiveNetworkWifiTransport()) && rawWifiSsid.isNullOrBlank()))
        ) {
            unregisterCallback()
            registerCallback()
        }
    }

    fun resolveForContextOrPacket(
        knownPlaces: List<KnownPlace>,
        forceOutsidePlace: Boolean = false
    ): Pair<KnownPlace?, ExcursionStateMachine.WifiIdentityAccessState> {
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val existingWifiContext = cachedWifiContext
        val wifiContext = if (
            existingWifiContext == null ||
            shouldRefreshWifiContextOnPacket(
                hasCachedContext = true,
                hasRegisteredCallback = wifiNetworkCallback != null,
                cachedAccessState = existingWifiContext.wifiIdentityAccessState,
                msSinceLastResolve = nowElapsedMs - lastWifiContextResolvedElapsedMs
            )
        ) {
            resolveCurrentWifiContext()
        } else {
            existingWifiContext
        }
        val matchedPlace = if (forceOutsidePlace) null else resolveMatchedKnownPlace(knownPlaces)
        val effectiveWifiAccess = if (forceOutsidePlace || matchedPlace != null) {
            ExcursionStateMachine.WifiIdentityAccessState.AVAILABLE
        } else {
            wifiContext.wifiIdentityAccessState
        }
        if (effectiveWifiAccess == ExcursionStateMachine.WifiIdentityAccessState.RESTRICTED_BY_OS &&
            needsBackgroundLocationUpgrade(
                hasFineLocation = AqlCollectorService.hasFineLocationPermission(context),
                hasBackgroundLocation = AqlCollectorService.hasBackgroundLocationPermission(context)
            ) &&
            !callbacks.isDemoOrScreenshotMode()
        ) {
            encounteredBackgroundWifiRestriction = true
        }
        return matchedPlace to effectiveWifiAccess
    }

    fun registerCallback() {
        val cm = connectivityManager ?: return
        try {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) {
                    mainHandler.post {
                        if (wifiNetworkCallback !== this) return@post
                        cachedWifiContext = null
                        activeWifiNetworks.putIfAbsent(
                            network,
                            AqlCollectorService.WifiNetworkIdentity(
                                ssid = null,
                                bssid = null,
                                isIdentityRedacted = true
                            )
                        )
                    }
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val wifiInfo = networkCapabilities.transportInfo as? WifiInfo
                    val identity = parseWifiIdentity(wifiInfo?.ssid, wifiInfo?.bssid)
                    mainHandler.post {
                        if (wifiNetworkCallback !== this) return@post
                        activeWifiNetworks[network] = identity
                        callbacks.onWifiNetworkChanged()
                    }
                }

                override fun onLost(network: Network) {
                    mainHandler.post {
                        if (wifiNetworkCallback !== this) return@post
                        activeWifiNetworks.remove(network)
                        callbacks.onWifiNetworkChanged()
                    }
                }
            }
            cm.registerNetworkCallback(request, callback)
            wifiNetworkCallback = callback
        } catch (_: Exception) {
        }
    }

    fun unregisterCallback() {
        val cb = wifiNetworkCallback
        wifiNetworkCallback = null
        activeWifiNetworks.clear()
        cachedWifiContext = null
        if (cb == null) return
        try {
            connectivityManager?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun getActiveWifiCapabilities(): NetworkCapabilities? = runCatching {
        val cm = connectivityManager ?: return null
        val activeNet = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(activeNet) ?: return null
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) caps else null
    }.getOrNull()

    private fun isActiveNetworkWifiTransport(): Boolean = getActiveWifiCapabilities() != null

    @Suppress("DEPRECATION")
    private fun readFallbackWifiIdentity(
        hasWifiTransport: Boolean,
        activeWifiCaps: NetworkCapabilities? = null
    ): AqlCollectorService.WifiNetworkIdentity? {
        if (!hasWifiTransport && activeWifiNetworks.isEmpty()) return null
        val cmIdentity = runCatching {
            val caps = activeWifiCaps ?: getActiveWifiCapabilities() ?: return@runCatching null
            val wifiInfo = caps.transportInfo as? WifiInfo ?: return@runCatching null
            parseWifiIdentity(wifiInfo.ssid, wifiInfo.bssid)
        }.getOrNull()
        if (cmIdentity != null && (cmIdentity.ssid != null || cmIdentity.bssid != null)) {
            return cmIdentity
        }
        return runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return@runCatching cmIdentity
            val info = wm.connectionInfo ?: return@runCatching cmIdentity
            val parsed = parseWifiIdentity(info.ssid, info.bssid)
            if (parsed.ssid != null || parsed.bssid != null) parsed else cmIdentity
        }.getOrDefault(cmIdentity)
    }

    private fun canReadWifiIdentityInCurrentState(): Boolean =
        AqlCollectorService.hasFineLocationPermission(context) &&
            (callbacks.hasLocationForegroundCapability() ||
                AqlCollectorService.hasBackgroundLocationPermission(context) ||
                callbacks.hasBoundUiClients())

    private fun resolveCurrentWifiContext(): AqlCollectorService.ResolvedWifiContext {
        val activeWifiCaps = getActiveWifiCapabilities()
        val hasActiveWifiTransport = activeWifiCaps != null
        val hasResolvedCallbackNetwork = activeWifiNetworks.values.any { it.ssid != null || it.bssid != null }
        val fallback = if (hasResolvedCallbackNetwork) {
            null
        } else {
            readFallbackWifiIdentity(hasActiveWifiTransport, activeWifiCaps)
        }
        val ctx = resolveWifiContext(
            activeNetworks = activeWifiNetworks.values,
            fallbackIdentity = fallback,
            hasActiveWifiTransport = hasActiveWifiTransport,
            canReadWifiIdentityInCurrentState = canReadWifiIdentityInCurrentState()
        )
        rawWifiSsid = ctx.ssid
        currentWifiBssid = ctx.bssid
        cachedWifiContext = ctx
        lastWifiContextResolvedElapsedMs = SystemClock.elapsedRealtime()
        return ctx
    }

    companion object {
        fun shouldRefreshWifiContextOnPacket(
            hasCachedContext: Boolean,
            hasRegisteredCallback: Boolean,
            cachedAccessState: ExcursionStateMachine.WifiIdentityAccessState?,
            msSinceLastResolve: Long
        ): Boolean {
            if (!hasCachedContext || !hasRegisteredCallback) return true
            val maxAgeMs = if (cachedAccessState == ExcursionStateMachine.WifiIdentityAccessState.TRANSIENT_UNKNOWN) {
                AqlCollectorService.WIFI_CONTEXT_TRANSIENT_RETRY_INTERVAL_MS
            } else {
                AqlCollectorService.WIFI_CONTEXT_FALLBACK_POLL_INTERVAL_MS
            }
            return msSinceLastResolve >= maxAgeMs
        }

        fun needsBackgroundLocationUpgrade(
            hasFineLocation: Boolean,
            hasBackgroundLocation: Boolean
        ): Boolean = hasFineLocation && !hasBackgroundLocation

        fun shouldShowBackgroundLocationStatusAction(
            wifiIdentityAccessState: ExcursionStateMachine.WifiIdentityAccessState,
            hasFineLocation: Boolean,
            hasBackgroundLocation: Boolean
        ): Boolean =
            wifiIdentityAccessState == ExcursionStateMachine.WifiIdentityAccessState.RESTRICTED_BY_OS &&
                needsBackgroundLocationUpgrade(hasFineLocation, hasBackgroundLocation)

        fun shouldShowAutoBackgroundLocationPrompt(
            encounteredRestriction: Boolean,
            hasFineLocation: Boolean,
            hasBackgroundLocation: Boolean,
            isPromptSuppressed: Boolean,
            isDemoOrScreenshotMode: Boolean
        ): Boolean =
            encounteredRestriction &&
                needsBackgroundLocationUpgrade(hasFineLocation, hasBackgroundLocation) &&
                !isPromptSuppressed &&
                !isDemoOrScreenshotMode

        fun parseWifiIdentity(rawSsid: String?, rawBssid: String?): AqlCollectorService.WifiNetworkIdentity {
            val trimmedSsid = rawSsid?.trim()?.removeSurrounding("\"")?.trim() ?: ""
            val isRedactedSsid = trimmedSsid.equals("<unknown ssid>", ignoreCase = true)
            val cleanSsid = trimmedSsid.takeIf { it.isNotEmpty() && !isRedactedSsid }

            val trimmedBssid = rawBssid?.trim() ?: ""
            val isRedactedBssid = trimmedBssid.equals("02:00:00:00:00:00", ignoreCase = true)
            val cleanBssid = trimmedBssid.takeIf { it.isNotEmpty() && !isRedactedBssid }

            val isIdentityRedacted = (cleanSsid == null && cleanBssid == null) &&
                (isRedactedSsid || isRedactedBssid)
            return AqlCollectorService.WifiNetworkIdentity(
                ssid = cleanSsid,
                bssid = cleanBssid,
                isIdentityRedacted = isIdentityRedacted
            )
        }

        fun resolveWifiContext(
            activeNetworks: Collection<AqlCollectorService.WifiNetworkIdentity>,
            fallbackIdentity: AqlCollectorService.WifiNetworkIdentity?,
            hasActiveWifiTransport: Boolean,
            canReadWifiIdentityInCurrentState: Boolean
        ): AqlCollectorService.ResolvedWifiContext {
            val resolvedActive = activeNetworks.lastOrNull { it.ssid != null || it.bssid != null }
            if (resolvedActive != null) {
                return AqlCollectorService.ResolvedWifiContext(
                    isWifiConnected = true,
                    ssid = resolvedActive.ssid,
                    bssid = resolvedActive.bssid,
                    wifiIdentityAccessState = ExcursionStateMachine.WifiIdentityAccessState.AVAILABLE
                )
            }
            if (fallbackIdentity != null && (fallbackIdentity.ssid != null || fallbackIdentity.bssid != null)) {
                return AqlCollectorService.ResolvedWifiContext(
                    isWifiConnected = true,
                    ssid = fallbackIdentity.ssid,
                    bssid = fallbackIdentity.bssid,
                    wifiIdentityAccessState = ExcursionStateMachine.WifiIdentityAccessState.AVAILABLE
                )
            }
            if (activeNetworks.isNotEmpty() || hasActiveWifiTransport) {
                val accessState = if (canReadWifiIdentityInCurrentState) {
                    ExcursionStateMachine.WifiIdentityAccessState.TRANSIENT_UNKNOWN
                } else {
                    ExcursionStateMachine.WifiIdentityAccessState.RESTRICTED_BY_OS
                }
                return AqlCollectorService.ResolvedWifiContext(
                    isWifiConnected = true,
                    ssid = null,
                    bssid = null,
                    wifiIdentityAccessState = accessState
                )
            }
            return AqlCollectorService.ResolvedWifiContext(
                isWifiConnected = false,
                ssid = null,
                bssid = null,
                wifiIdentityAccessState = ExcursionStateMachine.WifiIdentityAccessState.AVAILABLE
            )
        }
    }
}

package com.health.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.health.app.attempt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/*
 * Where the phone's connection stands: offline, a constrained one (a satellite link such as
 * T-Mobile's T-Satellite, or one Android marks bandwidth-constrained, or a very slow one), or an
 * ordinary one. Android's guide, "Develop for constrained satellite networks"
 * (developer.android.com/develop/connectivity/satellite/constrained-networks): the app opts in with
 * `android.telephony.PROPERTY_SATELLITE_DATA_OPTIMIZED` in the manifest, asks for networks without
 * NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED, and treats a network as constrained when that
 * capability is missing or the transport is satellite, sending only small, important things there.
 */

/** Why the app is saving data. */
enum class LowDataReason(val label: String) {
    /** A satellite link (TRANSPORT_SATELLITE). */
    SATELLITE("satellite"),
    /** Android says the network is bandwidth-constrained (no NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED). */
    CONSTRAINED("limited network"),
    /** A link Android measures as very slow. */
    SLOW("slow connection"),
}

/** The connection as the app sees it. [lowData] is set on a constrained link; null on an ordinary one or offline. */
data class NetState(val online: Boolean = true, val lowData: LowDataReason? = null) {
    val isLowData: Boolean get() = online && lowData != null

    /** You's and the deferred actions' note: "Low-data mode (satellite)". */
    val note: String? get() = lowData?.takeIf { online }?.let { "Low-data mode (${it.label})" }

    companion object {
        val OFFLINE = NetState(online = false)
        val NORMAL = NetState(online = true)
    }
}

/** What the classifier needs of a network's capabilities (Android's [NetworkCapabilities], or a test's). */
interface Capabilities {
    fun hasTransport(transport: Int): Boolean
    fun hasCapability(capability: Int): Boolean
    /** Android's estimate of the link's downstream speed in kbps (0 when unknown). */
    val downKbps: Int
}

/** Android's own [NetworkCapabilities] as [Capabilities]. */
class AndroidCapabilities(private val caps: NetworkCapabilities) : Capabilities {
    override fun hasTransport(transport: Int) = caps.hasTransport(transport)
    override fun hasCapability(capability: Int) = caps.hasCapability(capability)
    override val downKbps: Int get() = caps.linkDownstreamBandwidthKbps
}

object NetworkClass {
    /** NetworkCapabilities.TRANSPORT_SATELLITE (API 35; the same number on older versions, where nothing has it). */
    const val TRANSPORT_SATELLITE = 10

    /** NetworkCapabilities.NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED (API 36). */
    const val NOT_BANDWIDTH_CONSTRAINED = 37

    /** The first Android version that marks constrained networks (16). */
    const val CONSTRAINED_SDK = 36

    /**
     * At or under this downstream estimate the link counts as very slow (2G-like): what a phone
     * shows for a weak edge-of-coverage cell or a satellite link Android doesn't name as one.
     */
    const val SLOW_KBPS = 150

    /**
     * Where a network with [caps] stands, on Android [sdk]: offline without internet; low-data on
     * a satellite link, where Android 16 or later says it's bandwidth-constrained, or on a very
     * slow link; otherwise an ordinary one. A captive portal counts as offline until it's validated.
     */
    fun classify(caps: Capabilities?, sdk: Int): NetState {
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return NetState.OFFLINE
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) return NetState.OFFLINE
        val reason = when {
            caps.hasTransport(TRANSPORT_SATELLITE) -> LowDataReason.SATELLITE
            sdk >= CONSTRAINED_SDK && !caps.hasCapability(NOT_BANDWIDTH_CONSTRAINED) -> LowDataReason.CONSTRAINED
            caps.downKbps in 1..SLOW_KBPS -> LowDataReason.SLOW
            else -> null
        }
        return NetState(online = true, lowData = reason)
    }

    /**
     * The request the app watches (and asks WorkManager for) networks with: the internet, and on
     * Android 16 or later bandwidth-constrained ones too ("constrained networks are acceptable").
     */
    fun request(): NetworkRequest = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .apply(::allowConstrained)
        .build()

    /** [request], but only unmetered networks (Settings' "Sync on Wi-Fi only"). */
    fun unmeteredRequest(): NetworkRequest = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        .apply(::allowConstrained)
        .build()

    /**
     * Takes NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED out of a request. Requests carry it by default
     * from Android 15 (with the SDK extension that adds it) and 16; where the platform doesn't know
     * the capability, removing it throws, which leaves the request as it was.
     */
    // The capability's documented number, written out (as Android's guide allows) so the request
    // also works on Android 15 with the SDK extension that added it; lint only knows API 36's name.
    @android.annotation.SuppressLint("WrongConstant")
    private fun allowConstrained(builder: NetworkRequest.Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) attempt { builder.removeCapability(NOT_BANDWIDTH_CONSTRAINED) }
    }
}

/**
 * Watches the network the app would use (Android's best match for [NetworkClass.request]) and
 * keeps [state] current. Registering is quick and never waits on the network; until the first
 * callback the state is what Android says of the active network now. Anything ConnectivityManager
 * throws leaves the state "online, ordinary", as the app behaved before.
 */
class NetworkWatch(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(current())

    val state: StateFlow<NetState> = _state.asStateFlow()

    private fun current(): NetState = attempt {
        val m = manager ?: return@attempt NetState.NORMAL
        val network = m.activeNetwork ?: return@attempt NetState.OFFLINE
        NetworkClass.classify(m.getNetworkCapabilities(network)?.let(::AndroidCapabilities), Build.VERSION.SDK_INT)
    }.getOrDefault(NetState.NORMAL)

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            _state.value = NetworkClass.classify(AndroidCapabilities(caps), Build.VERSION.SDK_INT)
        }

        override fun onLost(network: Network) {
            _state.value = NetState.OFFLINE
        }

        override fun onUnavailable() {
            _state.value = NetState.OFFLINE
        }
    }

    /** Starts watching (once, from the app's start). */
    fun start() {
        val m = manager ?: return
        attempt {
            val thread = HandlerThread("NetworkWatch").apply { start() }
            val handler = Handler(thread.looper)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                m.registerBestMatchingNetworkCallback(NetworkClass.request(), callback, handler)
            } else {
                m.registerDefaultNetworkCallback(callback, handler)
            }
        }.onFailure { Log.w("NetworkWatch", "Couldn't watch the network: ${it.javaClass.simpleName}") }
    }

    /** A test's or a preview's state. */
    internal fun set(state: NetState) {
        _state.value = state
    }
}

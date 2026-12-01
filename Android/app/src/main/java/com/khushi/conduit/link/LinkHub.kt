package com.khushi.conduit.link

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Conduit Link as the interface sees it. [LinkService] owns the connection
 * and writes here; screens read it.
 */
object LinkHub {

    /** A Mac this phone can see, by Bonjour or because the Mac said where it is over adb. */
    data class FoundMac(val id: String?, val name: String, val hosts: List<String>, val port: Int)

    data class PairingPrompt(val code: String, val macName: String)

    /** The linked Mac's volume and brightness, 0–100; null where the Mac can't change one. */
    data class MacLevels(val volume: Int?, val muted: Boolean?, val brightness: Int?)

    /** Files on their way to the Mac: which one of how many, and how far along in all. */
    data class Sending(val file: Int, val files: Int, val fraction: Float)

    sealed interface Status {
        data object Off : Status
        data object Looking : Status
        data class Connecting(val macName: String) : Status
        data class Connected(val macName: String) : Status
        data class Failed(val message: String) : Status
    }

    data class State(
        val linked: List<LinkedMac> = emptyList(),
        val connectedId: String? = null,
        val status: Status = Status.Off,
        /** True while the person is adding a Mac. */
        val adding: Boolean = false,
        val found: List<FoundMac> = emptyList(),
        val pairing: PairingPrompt? = null,
        /** A paired Mac can ask for the hotspot over Bluetooth right now. */
        val hotspotRequestsReady: Boolean = false,
        /** Android is handing Conduit this phone's notifications. */
        val notificationsOn: Boolean = false,
        val sending: Sending? = null,
        val macLevels: MacLevels? = null,
        /** The address the link runs over right now. */
        val connectedHost: String? = null,
    )

    /** Tailscale's addresses, 100.64.0.0/10: reachable from any network. */
    fun isTailnet(host: String?): Boolean {
        val octets = host?.split('.')?.mapNotNull(String::toIntOrNull) ?: return false
        return octets.size == 4 && octets[0] == 100 && octets[1] in 64..127
    }

    private val mutable = MutableStateFlow(State())
    val state: StateFlow<State> = mutable

    internal fun update(change: (State) -> State) = mutable.update(change)
}

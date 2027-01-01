package ir.hojjat.aethervpn.ui.state

import ir.hojjat.aethervpn.ui.home.HomeUiState

/**
 * v2.39 state separation (prompt file structure, adapted to
 * the real architecture): MainActivity (Java) still owns all
 * VPN logic and pushes immutable [HomeUiState] snapshots;
 * this file names the aperture states and provides preview
 * mocks. No logic lives here.
 */
enum class ApertureState {
    Disconnected, Connecting, Connected, Error;

    companion object {
        fun of(status: Int): ApertureState = when (status) {
            1 -> Connecting
            2 -> Connected
            3 -> Error
            else -> Disconnected
        }
    }

    /** Honest aperture opening target per state. */
    val progressTarget: Float
        get() = when (this) {
            Disconnected -> 0f
            Connecting -> 0.45f
            Connected -> 1f
            Error -> 0.15f
        }
}

/**
 * Real WARP protocol choices (Settings pref "protocol"):
 * auto / wireguard / masque / gool. The starter's three
 * segments map onto these; Gool is real and stays.
 */
enum class VpnProtocol(val prefKey: String, val label: String) {
    AUTO("auto", "AUTO"),
    WIREGUARD("wireguard", "WG"),
    MASQUE("masque", "MASQUE"),
    GOOL("gool", "GOOL");

    companion object {
        fun fromPref(key: String?): VpnProtocol =
            entries.firstOrNull { it.prefKey == key } ?: AUTO
    }
}

/** Mock snapshots for @Preview only; never shipped data. */
object VpnPreviewStates {
    fun disconnected() = HomeUiState(
        dark = true, english = true, status = 0,
        statusText = "OFFLINE", helperText = "TAP TO CONNECT",
        locationTitle = "Germany", flag = "DE",
        providerText = "WARP", badge = "WireGuard",
        pingLabel = "PING", averageLabel = "AVERAGE SPEED",
        volumeLabel = "DATA USED", sessionLabel = "SESSION",
        secureTagline = "SECURE TUNNEL · ENCRYPTED",
        navSettings = "Settings",
    )

    fun connecting() = disconnected().copy(
        status = 1, statusText = "CONNECTING",
        helperText = "Finding the best route… 4s",
        sessionText = "00:04",
    )

    fun connected() = disconnected().copy(
        status = 2, statusText = "CONNECTED",
        helperText = "", sessionText = "12:34",
        pingText = "42 ms",
        averageDisplay = "186 Mbps",
        volumeDisplay = "1.24 GB",
        averageBps = 23_000_000f,
    )
}

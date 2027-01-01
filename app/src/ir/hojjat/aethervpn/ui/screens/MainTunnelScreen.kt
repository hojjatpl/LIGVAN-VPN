package ir.hojjat.aethervpn.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import ir.hojjat.aethervpn.ui.components.ConstellationMap
import ir.hojjat.aethervpn.ui.components.ConstellationNode
import ir.hojjat.aethervpn.ui.home.HomeCallbacks
import ir.hojjat.aethervpn.ui.home.HomeContent
import ir.hojjat.aethervpn.ui.home.HomeHost
import ir.hojjat.aethervpn.ui.home.HomeUiState
import ir.hojjat.aethervpn.ui.state.VpnPreviewStates
import ir.hojjat.aethervpn.ui.theme.LigvanTheme

/**
 * v2.39 screen entry (prompt structure, adapted): the real
 * tunnel screen is [HomeContent] fed by MainActivity; this
 * wrapper exists for previews of all three states plus the
 * control-deck constellation, with mock data only.
 */
private val previewCallbacks = object : HomeCallbacks {
    override fun onPower() {}
    override fun onLocationCard() {}
    override fun onSelectWarp() {}
    override fun onSelectRow(id: String) {}
    override fun onSegment(index: Int) {}
    override fun onTestLocations() {}
    override fun onDismissSheet() {}
    override fun onOpenSettings() {}
}

@Composable
private fun TunnelPreview(state: HomeUiState) {
    val host = HomeHost()
    host.state.value = state
    LigvanTheme(darkTheme = state.dark) {
        HomeContent(host, previewCallbacks)
    }
}

@Preview(name = "01 Disconnected", widthDp = 390, heightDp = 844)
@Composable
private fun PreviewDisconnected() =
    TunnelPreview(VpnPreviewStates.disconnected())

@Preview(name = "02 Connecting", widthDp = 390, heightDp = 844)
@Composable
private fun PreviewConnecting() =
    TunnelPreview(VpnPreviewStates.connecting())

@Preview(name = "03 Connected", widthDp = 390, heightDp = 844)
@Composable
private fun PreviewConnected() =
    TunnelPreview(VpnPreviewStates.connected())

@Preview(name = "Control deck constellation", widthDp = 390)
@Composable
private fun PreviewConstellation() {
    LigvanTheme(darkTheme = true) {
        ConstellationMap(
            nodes = listOf(
                ConstellationNode(
                    "de", "Germany", "42 ms", true, "Germany",
                ),
                ConstellationNode(
                    "nl", "Netherlands", "51 ms", false,
                    "Netherlands",
                ),
                ConstellationNode(
                    "ca", "Canada", "118 ms", false, "Canada",
                ),
                ConstellationNode(
                    "jp", "Japan", "164 ms", false, "Japan",
                ),
            ),
            english = true,
            onSelect = {},
        )
    }
}

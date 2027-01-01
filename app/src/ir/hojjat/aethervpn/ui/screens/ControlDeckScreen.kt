package ir.hojjat.aethervpn.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ir.hojjat.aethervpn.ui.components.ConstellationMap
import ir.hojjat.aethervpn.ui.components.ConstellationNode
import ir.hojjat.aethervpn.ui.components.PrecisionSegmented
import ir.hojjat.aethervpn.ui.components.PrecisionSwitch
import ir.hojjat.aethervpn.ui.state.VpnProtocol
import ir.hojjat.aethervpn.ui.theme.LigvanTheme
import ir.hojjat.aethervpn.ui.theme.VazirmatnFamily

/**
 * v2.39 control-deck section (prompt screen 03 lower half):
 * PROTOCOL segmented selector + precision switches. In the
 * real app these controls live in Settings (WARP protocol
 * rows, routing/split switches) and the location sheet
 * (constellation + list); this composable is the shared
 * deck language and its preview. Callers must wire it to
 * real settings only — no dead toggles ship.
 */
@Composable
fun ProtocolDeckSection(
    selected: VpnProtocol,
    onSelect: (VpnProtocol) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LigvanTheme.colors
    Column(modifier.fillMaxWidth()) {
        Text(
            "PROTOCOL",
            color = colors.textSecondary,
            style = TextStyle(
                fontFamily = VazirmatnFamily,
                fontWeight = FontWeight.Light,
                fontSize = 11.sp,
                letterSpacing = 3.sp,
            ),
        )
        Spacer(Modifier.height(8.dp))
        PrecisionSegmented(
            options = VpnProtocol.entries.map { it.label },
            selectedIndex = selected.ordinal,
            onSelect = { onSelect(VpnProtocol.entries[it]) },
            english = true,
        )
    }
}

@Preview(name = "Control deck", widthDp = 390, heightDp = 640)
@Composable
private fun PreviewControlDeck() {
    var protocol by remember { mutableStateOf(VpnProtocol.AUTO) }
    var split by remember { mutableStateOf(false) }
    LigvanTheme(darkTheme = true) {
        val colors = LigvanTheme.colors
        Column(
            Modifier.background(colors.canvas).padding(20.dp),
            verticalArrangement = Arrangement.Top,
        ) {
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
                modifier = Modifier.fillMaxWidth().height(170.dp),
            )
            Spacer(Modifier.height(20.dp))
            ProtocolDeckSection(protocol, { protocol = it })
            Spacer(Modifier.height(20.dp))
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "SPLIT TUNNEL",
                        color = colors.textPrimary,
                        style = TextStyle(
                            fontFamily = VazirmatnFamily,
                            fontWeight = FontWeight.Light,
                            fontSize = 13.sp,
                            letterSpacing = 2.sp,
                        ),
                    )
                    Text(
                        "Apps bypass VPN",
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                    )
                }
                PrecisionSwitch(
                    checked = split,
                    onCheckedChange = { split = it },
                    contentDescription = "Split tunnel",
                )
            }
        }
    }
}

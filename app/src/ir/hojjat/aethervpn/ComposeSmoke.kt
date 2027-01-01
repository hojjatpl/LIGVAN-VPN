package ir.hojjat.aethervpn

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import ir.hojjat.aethervpn.ui.components.FloatingPillNavBar
import ir.hojjat.aethervpn.ui.components.InlineNoticeBanner
import ir.hojjat.aethervpn.ui.components.StatKind
import ir.hojjat.aethervpn.ui.components.StatCard
import ir.hojjat.aethervpn.ui.components.IconBadge
import ir.hojjat.aethervpn.ui.components.BadgeTint
import ir.hojjat.aethervpn.ui.components.SegmentedPillControl
import ir.hojjat.aethervpn.ui.components.SoftCard
import ir.hojjat.aethervpn.ui.icons.LigvanIcons
import ir.hojjat.aethervpn.ui.theme.LigvanTheme

/**
 * Phase 1 compile proof: design system + primitives compile into the APK.
 * Not shown yet — existing screens remain unchanged until Phase 2+.
 */
@Composable
fun ComposeSmoke() {
    LigvanTheme {
        Column {
            SoftCard { IconBadge(LigvanIcons.Shield, BadgeTint.Brat) }
            StatCard(StatKind.Download, "Download", "—")
            StatCard(StatKind.Upload, "Upload", "—")
            SegmentedPillControl(listOf("Proton", "Windscribe"), 0, {})
            InlineNoticeBanner("Disconnect first")
            FloatingPillNavBar(selectedIndex = 0, onSelect = {})
        }
    }
}

package ir.hojjat.aethervpn.ui.icons

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import ir.hojjat.aethervpn.R

/**
 * Phosphor icon set for Compose.
 *
 * These reference the existing official Phosphor vector drawables already in
 * res/drawable (mechanically converted from @phosphor-icons/core, MIT) —
 * no hand-drawn paths, no Lucide, no Material icons. Duotone resources carry
 * the soft alpha background layer; *_regular resources are the crisp regular
 * weight for inactive/secondary states.
 */
object LigvanIcons {
    @DrawableRes val Home = R.drawable.ic_home
    @DrawableRes val HomeRegular = R.drawable.ic_home_regular
    @DrawableRes val Locations = R.drawable.ic_pin
    @DrawableRes val LocationsRegular = R.drawable.ic_pin_regular
    @DrawableRes val Settings = R.drawable.ic_settings
    @DrawableRes val SettingsRegular = R.drawable.ic_settings_regular
    @DrawableRes val Shield = R.drawable.ic_shield
    @DrawableRes val Power = R.drawable.ic_power
    @DrawableRes val Moon = R.drawable.ic_moon
    @DrawableRes val Sun = R.drawable.ic_sun
    @DrawableRes val Download = R.drawable.ic_download
    @DrawableRes val Upload = R.drawable.ic_upload
    @DrawableRes val Search = R.drawable.ic_search
    @DrawableRes val Lightning = R.drawable.ic_bolt
    @DrawableRes val Layers = R.drawable.ic_layers
    @DrawableRes val Globe = R.drawable.ic_globe
    @DrawableRes val Earth = R.drawable.ic_earth
    @DrawableRes val Sliders = R.drawable.ic_sliders
    @DrawableRes val Language = R.drawable.ic_language
    @DrawableRes val Info = R.drawable.ic_info
    @DrawableRes val Check = R.drawable.ic_check
    @DrawableRes val Chevron = R.drawable.ic_chevron
    @DrawableRes val Back = R.drawable.ic_back
    @DrawableRes val X = R.drawable.ic_x
    @DrawableRes val Lock = R.drawable.ic_lock
    @DrawableRes val Refresh = R.drawable.ic_refresh
    @DrawableRes val Bell = R.drawable.ic_bell
    // Official provider logo marks (brand colours, untinted).
    @DrawableRes val LogoProton = R.drawable.ic_logo_proton
    @DrawableRes val LogoWindscribe = R.drawable.ic_logo_windscribe
    @DrawableRes val LogoFirefox = R.drawable.ic_logo_firefox
    @DrawableRes val LogoCloudflare = R.drawable.ic_logo_cloudflare
}

@Composable
fun LigvanIcon(
    @DrawableRes icon: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = Color.Unspecified,
    mirrorInRtl: Boolean = false,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Icon(
        painter = painterResource(id = icon),
        contentDescription = contentDescription,
        tint = tint,
        modifier = modifier
            .size(24.dp)
            .then(
                if (mirrorInRtl && rtl) Modifier.graphicsLayer(scaleX = -1f)
                else Modifier
            ),
    )
}

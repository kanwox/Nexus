package com.github.mihomo.android.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import com.github.mihomo.android.R

/**
 * Local Material Symbols 24dp vector drawables bundled in `res/drawable/ic_ms_*.xml`.
 *
 * Directional glyphs (`ArrowBackIos`, `Article`, `ChevronRight`, `Redo`, `Rule`, `Undo`) declare
 * `android:autoMirrored="true"` so RTL layouts mirror them automatically.
 */
object NexusIcons {
    @DrawableRes val Add: Int = R.drawable.ic_ms_add
    @DrawableRes val AddCircle: Int = R.drawable.ic_ms_add_circle
    @DrawableRes val Apps: Int = R.drawable.ic_ms_apps
    @DrawableRes val ArrowBackIos: Int = R.drawable.ic_ms_arrow_back_ios
    @DrawableRes val ArrowDropDown: Int = R.drawable.ic_ms_arrow_drop_down
    @DrawableRes val Article: Int = R.drawable.ic_ms_article
    @DrawableRes val Bolt: Int = R.drawable.ic_ms_bolt
    @DrawableRes val Check: Int = R.drawable.ic_ms_check
    @DrawableRes val ChevronRight: Int = R.drawable.ic_ms_chevron_right
    @DrawableRes val Clear: Int = R.drawable.ic_ms_clear
    @DrawableRes val CloudDownload: Int = R.drawable.ic_ms_cloud_download
    @DrawableRes val CloudQueue: Int = R.drawable.ic_ms_cloud_queue
    @DrawableRes val Code: Int = R.drawable.ic_ms_code
    @DrawableRes val ContentCopy: Int = R.drawable.ic_ms_content_copy
    @DrawableRes val Description: Int = R.drawable.ic_ms_description
    @DrawableRes val Dns: Int = R.drawable.ic_ms_dns
    @DrawableRes val FilterList: Int = R.drawable.ic_ms_filter_list
    @DrawableRes val FolderZip: Int = R.drawable.ic_ms_folder_zip
    @DrawableRes val Info: Int = R.drawable.ic_ms_info
    @DrawableRes val Javascript: Int = R.drawable.ic_ms_javascript
    @DrawableRes val Lock: Int = R.drawable.ic_ms_lock
    @DrawableRes val MoreHoriz: Int = R.drawable.ic_ms_more_horiz
    @DrawableRes val Palette: Int = R.drawable.ic_ms_palette
    @DrawableRes val Public: Int = R.drawable.ic_ms_public
    @DrawableRes val Redo: Int = R.drawable.ic_ms_redo
    @DrawableRes val Refresh: Int = R.drawable.ic_ms_refresh
    @DrawableRes val Rule: Int = R.drawable.ic_ms_rule
    @DrawableRes val Search: Int = R.drawable.ic_ms_search
    @DrawableRes val Security: Int = R.drawable.ic_ms_security
    @DrawableRes val Settings: Int = R.drawable.ic_ms_settings
    @DrawableRes val SettingsOutlined: Int = R.drawable.ic_ms_settings_outlined
    @DrawableRes val Speed: Int = R.drawable.ic_ms_speed
    @DrawableRes val SwapVert: Int = R.drawable.ic_ms_swap_vert
    @DrawableRes val Terminal: Int = R.drawable.ic_ms_terminal
    @DrawableRes val Undo: Int = R.drawable.ic_ms_undo
    @DrawableRes val VpnKey: Int = R.drawable.ic_ms_vpn_key
    @DrawableRes val Warning: Int = R.drawable.ic_ms_warning
    @DrawableRes val Wifi: Int = R.drawable.ic_ms_wifi
    @DrawableRes val WifiTethering: Int = R.drawable.ic_ms_wifi_tethering

    @Composable
    fun painter(@DrawableRes resId: Int): Painter = painterResource(resId)
}

package com.magichandy.mobile.ui.live

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.magichandy.mobile.R
import com.magichandy.mobile.core.api.MotionFault
import com.magichandy.mobile.core.api.MotionFaultKind
import com.magichandy.mobile.ui.components.Banner
import com.magichandy.mobile.ui.components.BannerTone
import com.magichandy.mobile.ui.components.Card
import com.magichandy.mobile.ui.components.PageHeader
import com.magichandy.mobile.ui.format.Words
import com.magichandy.mobile.ui.theme.MagicHandyTheme
import java.util.Date

@Composable
private fun reason(fault: MotionFault) =
    stringResource(
        when (fault.kind) {
            MotionFaultKind.IntifaceDeviceRemoved -> R.string.fault_intiface_removed
            MotionFaultKind.IntifaceSessionFailed -> R.string.fault_intiface_session
            MotionFaultKind.Starved -> R.string.fault_starved
            MotionFaultKind.DevicePaused -> R.string.fault_paused
            MotionFaultKind.DeviceStopped -> R.string.fault_stopped
            MotionFaultKind.DeviceUnavailable -> R.string.fault_unavailable
            MotionFaultKind.DeliveryUncertain -> R.string.fault_delivery
            MotionFaultKind.MotionRejected -> R.string.fault_rejected
        }
    )

@Composable
internal fun FaultNotice(fault: MotionFault, onDetails: () -> Unit, onDevices: () -> Unit) {
    val bridge =
        fault.kind == MotionFaultKind.IntifaceDeviceRemoved ||
            fault.kind == MotionFaultKind.IntifaceSessionFailed
    val route =
        fault.routes
            .singleOrNull()
            ?.let { Words.connection(it) + stringResource(R.string.separator) }
            .orEmpty()
    Banner(
        tone = if (fault.unconfirmed > 0) BannerTone.Danger else BannerTone.Warn,
        title =
            stringResource(
                when {
                    fault.unconfirmed > 0 -> R.string.fault_unconfirmed
                    fault.pending > 0 -> R.string.fault_checking
                    else -> R.string.fault_title
                }
            ),
        body = reason(fault),
        actionLabel =
            if (bridge) stringResource(R.string.banner_open_devices)
            else stringResource(R.string.fault_details, route + Words.clockTime(fault.at)),
        onAction = if (bridge) onDevices else onDetails,
        hasIcon = true,
    )
}

@Composable
internal fun MotionFaultScreen(
    fault: MotionFault?,
    backLabel: String = stringResource(R.string.back_to_chat),
    onBack: () -> Unit,
) {
    val dim = MagicHandyTheme.dimens
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(dim.m),
        verticalArrangement = Arrangement.spacedBy(dim.s),
    ) {
        PageHeader(
            stringResource(R.string.last_motion_fault),
            backLabel,
            onBack,
        )
        if (fault != null) {
            Card(contentPadding = PaddingValues(dim.m)) {
                Text(reason(fault), style = MagicHandyTheme.type.title)
                val date =
                    java.text.DateFormat.getDateInstance()
                        .format(Date(fault.at.toEpochMilliseconds()))
                Text(
                    stringResource(R.string.fault_when, date, Words.clockTime(fault.at)),
                    style = MagicHandyTheme.type.small,
                )
                for (route in fault.routes) Text(Words.connection(route))
            }
            Card(
                caption = stringResource(R.string.fault_stop_delivery),
                contentPadding = PaddingValues(dim.m),
            ) {
                Text(
                    stringResource(
                        R.string.fault_counts,
                        fault.confirmed,
                        fault.unconfirmed,
                        fault.pending,
                    )
                )
            }
        }
    }
}

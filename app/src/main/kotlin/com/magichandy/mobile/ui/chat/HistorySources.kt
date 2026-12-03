package com.magichandy.mobile.ui.chat

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.magichandy.mobile.R
import com.magichandy.mobile.core.api.HistoryEvidence
import com.magichandy.mobile.core.api.HistoryOutcome
import com.magichandy.mobile.ui.components.AppButton
import com.magichandy.mobile.ui.format.Words
import com.magichandy.mobile.ui.theme.MagicHandyTheme

@Composable
internal fun historyText(history: HistoryEvidence, text: String): String =
    when (history.outcome) {
        HistoryOutcome.Verified -> text
        HistoryOutcome.Partial -> stringResource(R.string.history_partial, text)
        HistoryOutcome.Missing -> stringResource(R.string.history_missing)
        HistoryOutcome.Failed -> stringResource(R.string.history_failed)
    }

@Composable
internal fun HistorySources(history: HistoryEvidence) {
    var open by rememberSaveable { mutableStateOf(false) }
    AppButton(
        stringResource(R.string.history_sources, history.sources.distinctBy { it.entry }.size),
        { open = !open },
    )
    if (open)
        for (row in history.sources.distinctBy { it.entry }) {
            Text(
                stringResource(R.string.history_original, Words.clockTime(row.at), row.original),
                style = MagicHandyTheme.type.small,
            )
        }
}

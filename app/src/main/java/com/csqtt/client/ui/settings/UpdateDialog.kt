package com.csqtt.client.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.csqtt.client.AppUpdates
import com.csqtt.client.R
import com.csqtt.client.ui.components.Btn
import com.csqtt.client.ui.components.BtnKind
import com.csqtt.client.ui.components.Chip
import com.csqtt.client.ui.components.ChipKind
import com.csqtt.client.ui.components.DialogFrame
import com.csqtt.client.ui.components.TextBtn
import com.csqtt.client.ui.design.Csq
import com.csqtt.client.ui.design.Icons
import com.csqtt.client.ui.design.Shape
import com.csqtt.client.ui.design.Type
import com.csqtt.client.ui.shell.LocalOwners
import com.csqtt.client.ui.shell.LocalStore
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * «Доступно обновление» (P3 B6b-2, F-Update; D13, M-91): over every screen while [AppUpdates.offer] holds a release. Two
 * answers — «Позже» (a day) and «Обновить» (the release's page) — and Back or a tap beside it answer «Позже»: there is no
 * third way that leaves it to come back in an hour.
 */
@Composable
internal fun UpdateOfferDialog() {
    val offer by AppUpdates.offer.collectAsStateWithLifecycle()
    val release = offer ?: return
    val context = LocalContext.current
    val store = LocalStore.current
    val messages = LocalOwners.current.messages
    val colors = Csq.colors
    val postponed = stringResource(R.string.update_postponed)
    val later = {
        AppUpdates.postpone(store, release)
        messages.show(postponed)
    }
    DialogFrame(
        stringResource(R.string.update_title),
        onDismiss = later,
        actions = {
            TextBtn(stringResource(R.string.update_later), later)
            Btn(
                stringResource(R.string.update_update),
                {
                    AppUpdates.accept(store, release)
                    openOutside(context, release.releaseUrl, messages)
                },
                Modifier.defaultMinSize(minWidth = 140.dp), kind = BtnKind.Primary, icon = Icons.download,
                onClickLabel = stringResource(R.string.about_opens_outside),
            )
        },
    ) {
        val shown = release.versionTag.removePrefix("v")
        Text(stringResource(R.string.update_text, shown), style = Type.body, color = colors.text)
        Row(
            Modifier.fillMaxWidth().clip(Shape.context).background(colors.raised).border(1.dp, colors.lineSoft, Shape.context)
                .defaultMinSize(minHeight = 44.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                val day = releaseDay(release.publishedAt)
                Text(
                    if (day != null) stringResource(R.string.update_release_day, shown, day) else stringResource(R.string.update_release, shown),
                    style = Type.body, color = colors.text,
                )
                if (release.notes.isNotEmpty()) {
                    Text(release.notes, style = Type.sub, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (release.prerelease) Chip(stringResource(R.string.update_prerelease), kind = ChipKind.Warn, small = true)
        }
        Text(stringResource(R.string.update_later_note), style = Type.sub, color = colors.muted)
    }
}

/**
 * The day a release was published, as the dialog says it: «28 ноября», with the year when it is not this one; null for
 * none or one that does not read.
 */
internal fun releaseDay(publishedAt: String, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): String? {
    val day = runCatching { OffsetDateTime.parse(publishedAt).atZoneSameInstant(zone).toLocalDate() }.getOrNull() ?: return null
    // no-break spaces: «28 ноября» never splits across lines (the review's F3)
    val pattern = if (day.year == today.year) "d\u00A0MMMM" else "d\u00A0MMMM\u00A0yyyy"
    return DateTimeFormatter.ofPattern(pattern, Locale.forLanguageTag("ru")).format(day)
}

// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.gnsic.salep.R
import io.github.gnsic.salep.core.ProjectEntry
import io.github.gnsic.salep.core.Timebase
import io.github.gnsic.salep.ui.kit.Button
import io.github.gnsic.salep.ui.kit.ButtonKind
import io.github.gnsic.salep.ui.kit.Dialog
import io.github.gnsic.salep.ui.kit.ErrorText
import io.github.gnsic.salep.ui.kit.Field
import io.github.gnsic.salep.ui.kit.IconButton
import io.github.gnsic.salep.ui.kit.Icons
import io.github.gnsic.salep.ui.kit.Label
import io.github.gnsic.salep.ui.kit.Palette
import io.github.gnsic.salep.ui.kit.TopBar
import io.github.gnsic.salep.ui.kit.Type

private enum class ListDialog { None, Actions, Rename, Delete }

@Composable
fun ProjectListScreen(model: AppModel, entries: List<ProjectEntry>?) {
    var dialog by rememberSaveable { mutableStateOf(ListDialog.None) }
    var chosen by rememberSaveable { mutableIntStateOf(0) }

    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.projects)) {
            Button(stringResource(R.string.new_project), model::newProject, Modifier.padding(end = 12.dp), ButtonKind.Main)
        }
        // Only one of the two, because a list on top would hide the message from screen readers.
        if (entries?.isEmpty() == true) {
            Column(
                Modifier.weight(1f).fillMaxWidth().padding(32.dp),
                Arrangement.Center,
                Alignment.CenterHorizontally,
            ) {
                Label(stringResource(R.string.no_projects))
                Label(stringResource(R.string.no_projects_hint), style = Type.small)
            }
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(entries.orEmpty(), { it.number }) { entry ->
                    ProjectRow(entry, onOpen = { model.open(entry.number) }) {
                        chosen = entry.number
                        dialog = ListDialog.Actions
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            Arrangement.SpaceBetween,
            Alignment.CenterVertically,
        ) {
            Label(stringResource(R.string.version, model.coreVersion), style = Type.small)
            Button(stringResource(R.string.licenses), model::showLicenses)
        }
    }

    val entry = entries?.find { it.number == chosen }
    val close = {
        dialog = ListDialog.None
        model.clearProblem()
    }
    when {
        entry != null && dialog == ListDialog.Actions -> ActionsDialog(entry, close) { dialog = it }
        entry != null && dialog == ListDialog.Rename -> RenameDialog(model, entry, close)
        entry != null && dialog == ListDialog.Delete -> DeleteDialog(entry, close) {
            close()
            model.delete(entry.number)
        }
        else -> model.problem?.let { ProblemDialog(it, model::clearProblem) }
    }
}

@Composable
private fun ProjectRow(entry: ProjectEntry, onOpen: () -> Unit, onMore: () -> Unit) {
    val state = entry.state
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).background(Palette.panel),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .clickable(enabled = state != null, onClick = onOpen)
                .defaultMinSize(minHeight = 88.dp)
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(if (state == null) Modifier.size(56.dp) else Modifier.size(56.dp).canvasShape(state.canvas))
            Column {
                if (state == null) {
                    Label(stringResource(R.string.unnamed_project, entry.number), maxLines = 1)
                    ErrorText(problemText(entry.problem.orEmpty()))
                } else {
                    Label(state.name, maxLines = 1)
                    Label("${sizeText(state.canvas)}, ${rateText(state.timebase)}", style = Type.small)
                    Label(stringResource(R.string.length_and_changed, entry.duration, changedText(entry.modified)), style = Type.small)
                }
            }
        }
        IconButton(Icons.More, stringResource(R.string.more_actions, entry.title()), onMore)
    }
}

@Composable
private fun changedText(time: Long): String {
    val now = System.currentTimeMillis()
    if (now - time < DateUtils.MINUTE_IN_MILLIS) return stringResource(R.string.just_now)
    val style = DateUtils.FORMAT_ABBREV_RELATIVE
    return DateUtils.getRelativeTimeSpanString(time, now, DateUtils.MINUTE_IN_MILLIS, style).toString()
}

@Composable
private fun ProjectEntry.title(): String = state?.name ?: stringResource(R.string.unnamed_project, number)

@Composable
fun rateText(timebase: Timebase): String = stringResource(R.string.frame_rate, timebase.label)

@Composable
private fun ActionsDialog(entry: ProjectEntry, onDismiss: () -> Unit, onChoose: (ListDialog) -> Unit) {
    Dialog(entry.title(), onDismiss, actions = { Button(stringResource(R.string.cancel), onDismiss) }) {
        if (entry.state != null) {
            Button(stringResource(R.string.rename), { onChoose(ListDialog.Rename) }, Modifier.fillMaxWidth())
        }
        Button(stringResource(R.string.delete), { onChoose(ListDialog.Delete) }, Modifier.fillMaxWidth(), ButtonKind.Danger)
    }
}

@Composable
private fun RenameDialog(model: AppModel, entry: ProjectEntry, onDismiss: () -> Unit) {
    val name = rememberTextFieldState(entry.state?.name.orEmpty())
    ClearProblemOnChange(model, name.text.toString())
    Dialog(
        stringResource(R.string.rename_title),
        onDismiss,
        actions = {
            Button(stringResource(R.string.cancel), onDismiss)
            Button(stringResource(R.string.rename), { model.rename(entry.number, name.text.toString(), onDismiss) }, kind = ButtonKind.Main)
        },
    ) {
        Field(stringResource(R.string.name), name)
        model.problem?.let { ErrorText(problemText(it)) }
    }
}

@Composable
private fun DeleteDialog(entry: ProjectEntry, onDismiss: () -> Unit, onDelete: () -> Unit) {
    Dialog(
        stringResource(R.string.delete_title, entry.title()),
        onDismiss,
        actions = {
            Button(stringResource(R.string.cancel), onDismiss)
            Button(stringResource(R.string.delete), onDelete, kind = ButtonKind.Danger)
        },
    ) { Label(stringResource(R.string.delete_explanation)) }
}

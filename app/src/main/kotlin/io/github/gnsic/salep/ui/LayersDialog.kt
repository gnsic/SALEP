// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.github.gnsic.salep.R
import io.github.gnsic.salep.core.Clip
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.Track
import io.github.gnsic.salep.core.TrackKind
import io.github.gnsic.salep.ui.kit.Button
import io.github.gnsic.salep.ui.kit.ButtonKind
import io.github.gnsic.salep.ui.kit.Dialog
import io.github.gnsic.salep.ui.kit.ErrorText
import io.github.gnsic.salep.ui.kit.IconButton
import io.github.gnsic.salep.ui.kit.Icons
import io.github.gnsic.salep.ui.kit.Label
import io.github.gnsic.salep.ui.kit.Slider
import io.github.gnsic.salep.ui.kit.Type

@Composable
fun kindName(kind: TrackKind): String = stringResource(
    when (kind) {
        TrackKind.VIDEO -> R.string.kind_video
        TrackKind.IMAGE -> R.string.kind_image
        TrackKind.AUDIO -> R.string.kind_sound
        TrackKind.TEXT -> R.string.kind_text
    },
)

/** The name of its file, or its words in one line. */
fun ProjectState.nameOf(clip: Clip): String =
    clip.text?.text?.trim()?.replace('\n', ' ') ?: asset(clip.asset)?.name.orEmpty()

@Composable
private fun layerName(project: ProjectState, track: Track): String =
    stringResource(R.string.layer, kindName(track.kind), track.clips.firstOrNull()?.let(project::nameOf).orEmpty())

/** Adds something at the playhead that overlaps what is there. */
@Composable
fun AddLayerDialog(model: AppModel, project: ProjectState, onPick: (TrackKind) -> Unit, onText: () -> Unit, onDismiss: () -> Unit) {
    Dialog(
        stringResource(R.string.add_layer),
        onDismiss,
        actions = { Button(stringResource(R.string.cancel), onDismiss) },
    ) {
        Label(stringResource(R.string.add_layer_explanation), style = Type.small)
        for (kind in listOf(TrackKind.VIDEO, TrackKind.IMAGE, TrackKind.AUDIO)) {
            Button(
                kindName(kind),
                {
                    onDismiss()
                    onPick(kind)
                },
                Modifier.fillMaxWidth(),
            )
        }
        Button(kindName(TrackKind.TEXT), onText, Modifier.fillMaxWidth())
        model.problem?.let { ErrorText(problemText(it)) }
        if (project.assets.isNotEmpty()) Label(stringResource(R.string.files_in_project), style = Type.small)
        for (asset in project.assets) {
            val canUse = asset.hasIndex || asset.kind != TrackKind.VIDEO
            Button(asset.name, { model.insertOnLayer(asset.id, onDismiss) }, Modifier.fillMaxWidth(), enabled = canUse)
        }
    }
}

/** All layers in the order of the timeline, the highest one first. */
@Composable
fun LayersDialog(model: AppModel, project: ProjectState, onDismiss: () -> Unit) {
    Dialog(
        stringResource(R.string.layers),
        onDismiss,
        actions = { Button(stringResource(R.string.close), onDismiss, kind = ButtonKind.Main) },
    ) {
        Label(stringResource(R.string.layers_explanation), style = Type.small)
        model.problem?.let { ErrorText(problemText(it)) }
        for ((at, track) in project.tracks.withIndex().reversed()) {
            if (track.clips.isEmpty()) continue
            val name = layerName(project, track)
            Column {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Label(name, Modifier.weight(1f), maxLines = 2)
                    // The order of sounds makes no difference.
                    if (track.kind != TrackKind.AUDIO) {
                        val (above, below) = project.tracks.getOrNull(at + 1) to project.tracks.getOrNull(at - 1)
                        IconButton(
                            Icons.Up, stringResource(R.string.move_up, name), { model.moveLayer(track.id, up = true) },
                            enabled = above != null,
                        )
                        IconButton(
                            Icons.Down, stringResource(R.string.move_down, name), { model.moveLayer(track.id, up = false) },
                            enabled = below != null && below.kind != TrackKind.AUDIO,
                        )
                    }
                    IconButton(Icons.Delete, stringResource(R.string.delete_layer, name), { model.deleteLayer(track.id) })
                }
                if (track.kind.hasSound) VolumeSlider(model, track, name)
            }
        }
    }
}

@Composable
fun VolumeDialog(model: AppModel, project: ProjectState, track: Track, onDismiss: () -> Unit) {
    val name = layerName(project, track)
    Dialog(
        name,
        onDismiss,
        actions = { Button(stringResource(R.string.close), onDismiss, kind = ButtonKind.Main) },
    ) {
        Column(verticalArrangement = Arrangement.Top) { VolumeSlider(model, track, name) }
        model.problem?.let { ErrorText(problemText(it)) }
    }
}

/** The edit comes once, when the finger lets go. */
@Composable
private fun VolumeSlider(model: AppModel, track: Track, name: String) {
    var volume by remember(track.id, track.volume) { mutableIntStateOf(track.volume) }
    Label(stringResource(R.string.volume, volume), style = Type.small)
    Slider(stringResource(R.string.volume_of, name), volume, 0..MOST_VOLUME, step = 5, onChange = { volume = it }) {
        if (volume != track.volume) model.setVolume(track.id, volume)
    }
}

private const val MOST_VOLUME = 200

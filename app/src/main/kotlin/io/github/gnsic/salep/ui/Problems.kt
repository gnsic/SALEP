// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import io.github.gnsic.salep.R
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.media.ExportException
import io.github.gnsic.salep.media.VideoException
import io.github.gnsic.salep.ui.kit.Button
import io.github.gnsic.salep.ui.kit.Dialog
import io.github.gnsic.salep.ui.kit.Label

/** Explains a [AppModel.problem] in the user's words. */
@Composable
fun problemText(code: String): String = when (code) {
    "invalidName" -> stringResource(R.string.problem_name)
    "invalidCanvas" -> stringResource(R.string.problem_canvas)
    "unsupportedSchema" -> stringResource(R.string.problem_newer)
    ProjectStore.UNREADABLE, "invalidJson" -> stringResource(R.string.problem_damaged)
    AppModel.CANNOT_ENCODE -> stringResource(R.string.problem_encoder)
    AppModel.NOT_KEPT -> stringResource(R.string.problem_not_kept)
    VideoException.UNREADABLE -> stringResource(R.string.problem_unreadable)
    VideoException.NO_VIDEO -> stringResource(R.string.problem_no_video)
    VideoException.UNSUPPORTED -> stringResource(R.string.problem_unsupported)
    VideoException.NO_SOUND -> stringResource(R.string.problem_no_audio)
    VideoException.UNSUPPORTED_FILE -> stringResource(R.string.problem_unsupported_file)
    "tooManyLayers" -> stringResource(R.string.problem_too_many_layers)
    "invalidText" -> stringResource(R.string.problem_text)
    "assetTooShort" -> stringResource(R.string.problem_too_short)
    "emptyClip" -> stringResource(R.string.problem_clip_too_short)
    "invalidTimestamps", "invalidAsset" -> stringResource(R.string.problem_timing)
    AppModel.NO_SOUND -> stringResource(R.string.problem_no_sound)
    AppModel.EXPORT_STOPPED -> stringResource(R.string.problem_export_stopped)
    ExportException.MISSING -> stringResource(R.string.problem_export_missing)
    ExportException.ENCODING -> stringResource(R.string.problem_export_encoding)
    ExportException.SOURCE -> stringResource(R.string.problem_export_source)
    ExportException.TOO_LARGE -> stringResource(R.string.problem_export_too_large)
    AppModel.STORAGE -> stringResource(R.string.problem_storage)
    else -> stringResource(R.string.problem_other, code)
}

/** Stops showing an old problem as soon as someone starts to correct it. */
@Composable
fun ClearProblemOnChange(model: AppModel, vararg input: Any) = LaunchedEffect(*input) { model.clearProblem() }

@Composable
fun ProblemDialog(code: String, onDismiss: () -> Unit) {
    Dialog(
        title = stringResource(R.string.problem_title),
        onDismiss = onDismiss,
        actions = { Button(stringResource(R.string.close), onDismiss) },
    ) { Label(problemText(code)) }
}

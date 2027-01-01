// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.gnsic.salep.R
import io.github.gnsic.salep.ui.kit.Label
import io.github.gnsic.salep.ui.kit.TopBar
import io.github.gnsic.salep.ui.kit.Type

/** The files in the APK that [LicensesScreen] shows, in this order. Gradle copies them from the repository. */
val LICENSE_FILES = listOf("THIRD_PARTY_LICENSES.txt", "LICENSE")

private val EmptyLine = Regex("""\n\s*\n""")

/** Splits a text with fixed line breaks into paragraphs that fit any screen. Lists keep their lines. */
fun paragraphs(text: String): List<String> = text.split(EmptyLine).map(String::trim).filter(String::isNotEmpty).map { block ->
    val joined = block.lines().joinToString(" ", transform = String::trim)
    if (joined.startsWith("- ")) joined.replace(" - ", "\n- ") else joined
}

@Composable
fun LicensesScreen(model: AppModel, paragraphs: List<String>) {
    BackHandler(onBack = model::showList)
    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.licenses), model::showList, stringResource(R.string.back))
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { Label(stringResource(R.string.salep_license, model.coreVersion)) }
            items(paragraphs) { Label(it, style = Type.small) }
        }
    }
}

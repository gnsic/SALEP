// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.tween
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.gnsic.salep.R
import io.github.gnsic.salep.core.Clip
import io.github.gnsic.salep.core.Grip
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.Thumbnail
import io.github.gnsic.salep.media.Filmstrip
import io.github.gnsic.salep.ui.kit.Palette
import io.github.gnsic.salep.ui.kit.TouchTarget
import io.github.gnsic.salep.ui.kit.Type
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val RulerHeight = 24.dp
private val ClipHeight = 56.dp
private val Margin = 8.dp
private val HandleWidth = 16.dp

/** How near a cut something has to be to jump to it. */
private val SnapDistance = 8.dp

/** Room for one timecode on the ruler. */
private val MarkDistance = 96.dp

/** A frame is never wider than this, or than a thumbnail of the widest video. */
private val WidestFrame = 100.dp

/** Near the sides, a drag also scrolls. This is how far per second at the very edge. */
private val EdgeWidth = 48.dp
private val EdgeSpeed = 800.dp

/**
 * The clips of the project, with their filmstrips. The playhead stays in the middle.
 *
 * Dragging scrolls, two fingers zoom, and a tap selects a clip. A selected clip has a handle at each
 * end that trims it. Holding a clip picks it up to move it.
 */
@Composable
fun Timeline(model: AppModel, project: ProjectState) {
    val density = LocalDensity.current
    val view = rememberSaveable(saver = TimelineView.Saver) { TimelineView() }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val gestures = remember(model, view) { TimelineGestures(model, view, density, scope, haptics) }
    val state by rememberUpdatedState(project)
    gestures.project = project

    LaunchedEffect(view.width, project.length) {
        if (view.width > 0 && view.pixelsPerFrame == 0f) view.fit(project.length, gestures.widestFrame())
    }
    LaunchedEffect(project.timebase) { view.countIn(project.timebase, gestures.widestFrame()) }
    // Buttons and edits move the playhead too. A finger moves the view itself.
    LaunchedEffect(model.frame, gestures.isMoving, project.timebase) {
        if (!gestures.isMoving) view.center = model.frame.toDouble()
    }
    LaunchedEffect(model.drag != null) { if (model.drag != null) gestures.followFinger() }

    val height = with(density) { ClipHeight.roundToPx() }
    val strip by remember(model, view, height) {
        derivedStateOf { thumbnailsIn(model, view, state, height) }
    }
    LaunchedEffect(model, height) {
        snapshotFlow { strip }.collect { all ->
            val (visible, near) = all.partition { view.xOf(it.end) > 0 && view.xOf(it.start) < view.width }
            model.wantThumbnails(visible + near, height)
        }
    }

    val description = stringResource(R.string.timeline)
    Box(
        Modifier
            .fillMaxWidth()
            .height(RulerHeight + ClipHeight + Margin * 2)
            .clipToBounds()
            // Otherwise, a drag that starts at a side would go back to the list of projects.
            .systemGestureExclusion()
            .onSizeChanged { view.width = it.width }
            .semantics {
                contentDescription = description
                stateDescription = model.timecode
                progressBarRangeInfo = ProgressBarRangeInfo(model.frame.toFloat(), 0f..maxOf(project.length - 1, 1).toFloat())
                setProgress { target ->
                    model.seek(target.roundToLong())
                    true
                }
            }
            .pointerInput(gestures) { gestures.listen(this) },
    ) {
        TimelinePicture(model, view, project, height) { strip }
        ClipNodes(model, view, project)
    }
}

/** All thumbnails on the screen, and half a screen further on both sides. */
private fun thumbnailsIn(model: AppModel, view: TimelineView, project: ProjectState, height: Int): List<Thumbnail> {
    if (view.pixelsPerFrame == 0f) return emptyList()
    val from = maxOf(view.frameAt(-view.width / 2f), 0)
    val to = view.frameAt(view.width * 1.5f) + 1
    return project.clips.map { shown(model, it) }.filter { it.start < to && it.end > from }.flatMap { clip ->
        val asset = project.assets.first { it.id == clip.asset }
        model.thumbnails(clip, from, to, view.framesToCover(Filmstrip.widthFor(asset, height).toFloat()))
    }
}

/** A clip that is being dragged is already drawn where it will be. */
private fun shown(model: AppModel, clip: Clip): Clip = model.drag?.landing?.clip?.takeIf { it.id == clip.id } ?: clip

@Composable
private fun TimelinePicture(
    model: AppModel,
    view: TimelineView,
    project: ProjectState,
    height: Int,
    strip: () -> List<Thumbnail>,
) {
    val text = rememberTextMeasurer(cacheSize = 32)
    Canvas(Modifier.fillMaxSize()) {
        if (view.pixelsPerFrame == 0f) return@Canvas
        drawRuler(model, view, text)
        val top = (RulerHeight + Margin).toPx()
        val clips = project.clips.map { shown(model, it) }
        for (clip in clips) drawClip(view, clip, top)
        // Reading this draws the picture again when a thumbnail is ready.
        if (model.newThumbnails >= 0) {
            for (thumbnail in strip()) {
                model.thumbnail(thumbnail, height)?.let { drawThumbnail(view, thumbnail, it, top) }
            }
        }
        clips.firstOrNull { it.id == model.selected }?.let { drawSelection(view, it, top) }
        drawPlayhead(view.xOf(model.frame))
        model.drag?.let { drawTimecode(text, model.timecodeAt(it.landing.to), view.xOf(it.landing.to)) }
    }
}

private fun DrawScope.drawRuler(model: AppModel, view: TimelineView, text: TextMeasurer) {
    val step = model.rulerStep(view.framesToCover(MarkDistance.toPx()))
    var mark = maxOf(view.frameAt(-MarkDistance.toPx()), 0) / step * step
    while (view.xOf(mark) < size.width) {
        val x = view.xOf(mark)
        drawLine(Palette.line, Offset(x, 0f), Offset(x, RulerHeight.toPx()), 1.dp.toPx())
        drawText(text.measure(model.timecodeAt(mark), Type.tiny), topLeft = Offset(x + 4.dp.toPx(), 2.dp.toPx()))
        mark += step
    }
}

private fun DrawScope.drawClip(view: TimelineView, clip: Clip, top: Float) {
    val left = maxOf(view.xOf(clip.start), 0f)
    val right = minOf(view.xOf(clip.end) - 1.dp.toPx(), size.width)
    if (left < right) drawRect(Palette.control, Offset(left, top), Size(right - left, ClipHeight.toPx()))
}

/**
 * When every frame has its own thumbnail, all of it is visible. Further out, each one covers the
 * frames that it stands for, and loses a little at the top and bottom.
 */
private fun DrawScope.drawThumbnail(view: TimelineView, thumbnail: Thumbnail, picture: ImageBitmap, top: Float) {
    val left = view.xOf(thumbnail.start)
    val space = view.xOf(thumbnail.end) - left
    if (left > size.width || left + space < 0) return
    val isWhole = view.framesToCover(picture.width.toFloat()) == 1L
    val scale = if (isWhole) 1f else maxOf(space / picture.width, 1f)
    val source = IntSize(
        minOf((space / scale).roundToInt(), picture.width).coerceAtLeast(1),
        (picture.height / scale).roundToInt(),
    )
    clipRect(left, top, left + space - if (isWhole) 1.dp.toPx() else 0f, top + ClipHeight.toPx()) {
        drawImage(
            picture,
            srcOffset = IntOffset(0, (picture.height - source.height) / 2),
            srcSize = source,
            dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
            dstSize = IntSize((source.width * scale).roundToInt(), (source.height * scale).roundToInt()),
        )
    }
}

/** An outline, and a handle on each side. They are outside the clip, so they hide no frame. */
private fun DrawScope.drawSelection(view: TimelineView, clip: Clip, top: Float) {
    val (left, right) = view.xOf(clip.start) to view.xOf(clip.end)
    val (bottom, line, wide) = Triple(top + ClipHeight.toPx(), 2.dp.toPx(), HandleWidth.toPx())
    val (from, to) = maxOf(left, -line) to minOf(right, size.width + line)
    for (y in listOf(top, bottom)) drawLine(Palette.text, Offset(from, y), Offset(to, y), line)
    for (x in listOf(left - wide, right)) {
        drawRoundRect(
            Palette.text, Offset(x, top - line / 2), Size(wide, ClipHeight.toPx() + line), CornerRadius(4.dp.toPx()),
        )
        val (middle, length) = x + wide / 2 to 8.dp.toPx()
        val y = (top + bottom) / 2
        drawLine(Palette.window, Offset(middle, y - length), Offset(middle, y + length), line)
    }
}

/** Dark on both sides, so that it is visible on any picture. */
private fun DrawScope.drawPlayhead(x: Float) {
    val (line, edge) = 2.dp.toPx() to 1.dp.toPx()
    drawRect(Palette.window, Offset(x - line / 2 - edge, 0f), Size(line + 2 * edge, size.height))
    drawRect(Palette.text, Offset(x - line / 2, 0f), Size(line, size.height))
}

/** The exact time that a drag is at, on the ruler. */
private fun DrawScope.drawTimecode(text: TextMeasurer, timecode: String, x: Float) {
    val label = text.measure(timecode, Type.tiny.copy(color = Palette.window))
    val padding = 4.dp.toPx()
    val width = label.size.width + 2 * padding
    val left = (x - width / 2).coerceIn(0f, maxOf(size.width - width, 0f))
    drawRoundRect(Palette.text, Offset(left, 0f), Size(width, RulerHeight.toPx()), CornerRadius(4.dp.toPx()))
    drawText(label, topLeft = Offset(left + padding, (RulerHeight.toPx() - label.size.height) / 2))
}

/** Tells screen readers where the clips and handles are, because they cannot see a drawing. */
@Composable
private fun ClipNodes(model: AppModel, view: TimelineView, project: ProjectState) {
    val visible by remember(model, view, project) {
        derivedStateOf {
            project.clips.withIndex().filter { (_, clip) ->
                view.pixelsPerFrame > 0 && shown(model, clip).let { view.xOf(it.end) > 0 && view.xOf(it.start) < view.width }
            }
        }
    }
    for ((index, clip) in visible) {
        key(clip.id) {
            val name = stringResource(R.string.clip, index + 1, project.assets.first { it.id == clip.asset }.name)
            val isSelected = clip.id == model.selected
            Spacer(
                Modifier.clipNode {
                    val (start, end) = shown(model, clip).let { view.xOf(it.start) to view.xOf(it.end) }
                    // A narrow clip can also be selected right next to it.
                    val spare = maxOf(TouchTarget.toPx() - (end - start), 0f) / 2
                    start - spare to end + spare
                }.semantics {
                    contentDescription = name
                    selected = isSelected
                    onClick {
                        model.select(if (isSelected) null else clip.id)
                        true
                    }
                },
            )
            if (isSelected) {
                val (startLabel, endLabel) = stringResource(R.string.clip_start) to stringResource(R.string.clip_end)
                Spacer(
                    Modifier.clipNode { view.xOf(shown(model, clip).start).let { it - TouchTarget.toPx() to it } }
                        .semantics { contentDescription = startLabel },
                )
                Spacer(
                    Modifier.clipNode { view.xOf(shown(model, clip).end).let { it to it + TouchTarget.toPx() } }
                        .semantics { contentDescription = endLabel },
                )
            }
        }
    }
}

/** Puts something over the clips, between two places on the screen. */
private fun Modifier.clipNode(sides: Density.() -> Pair<Float, Float>): Modifier = layout { measurable, constraints ->
    val (left, right) = sides()
    val from = left.roundToInt().coerceIn(0, constraints.maxWidth)
    val to = right.roundToInt().coerceIn(from, constraints.maxWidth)
    val node = measurable.measure(Constraints.fixed(to - from, ClipHeight.roundToPx()))
    layout(constraints.maxWidth, constraints.maxHeight) { node.place(from, (RulerHeight + Margin).roundToPx()) }
}

/** What fingers do on the timeline. */
private class TimelineGestures(
    private val model: AppModel,
    private val view: TimelineView,
    density: Density,
    private val scope: CoroutineScope,
    private val haptics: HapticFeedback,
) : Density by density {
    lateinit var project: ProjectState

    /** While this is true, the view leads and the playhead follows. Otherwise it is the other way round. */
    var isMoving by mutableStateOf(false)
        private set

    private var moving: Job? = null

    /** Where the finger is that holds a clip, and how far from the edge it took hold. */
    private var finger = 0f
    private var held = 0f

    private enum class Intent { TAP, SCROLL, ZOOM, NOTHING }

    suspend fun listen(input: PointerInputScope) = input.awaitEachGesture {
        val down = awaitFirstDown()
        val wasMoving = isMoving
        stop()
        val grip = handleAt(down.position.x)
        val clip = clipAt(down.position.x)
        val intent = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { intentOf(down) }
        when {
            // Also without waiting, a handle is taken by dragging it.
            grip != null && (intent == Intent.SCROLL || intent == null) -> hold(down, selectedClip(), grip)
            intent == null && clip != null -> {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                hold(down, clip, Grip.CLIP)
            }
            // A tap that stops the clips from flying on, or that only touches a handle, changes nothing.
            intent == Intent.TAP -> if (!wasMoving && (clip != null || grip == null)) {
                model.select(clip?.id?.takeIf { it != model.selected })
            }
            intent != Intent.NOTHING -> scrollOrZoom()
        }
    }

    /** Waits until it is clear what a touch is going to be. */
    private suspend fun AwaitPointerEventScope.intentOf(down: PointerInputChange): Intent {
        while (true) {
            val event = awaitPointerEvent()
            if (event.changes.count { it.pressed } > 1) return Intent.ZOOM
            val change = event.changes.firstOrNull { it.id == down.id } ?: return Intent.NOTHING
            if (change.isConsumed) return Intent.NOTHING
            if (change.changedToUp()) return Intent.TAP
            if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) return Intent.SCROLL
        }
    }

    private suspend fun AwaitPointerEventScope.scrollOrZoom() {
        val velocity = VelocityTracker()
        var hasZoomed = false
        // A finger and the sound cannot both say where the playhead is.
        model.pause()
        isMoving = true
        // Where the view would be without snapping.
        var raw = view.center
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.filter { it.pressed }
            if (pressed.size > 1) {
                if (!hasZoomed) view.center = model.frame.toDouble()
                hasZoomed = true
                view.zoomBy(event.calculateZoom(), project.length, widestFrame())
            } else if (!hasZoomed && pressed.isNotEmpty()) {
                velocity.addPointerInputChange(pressed[0])
                view.center = raw
                view.scrollBy(-pressed[0].positionChange().x)
                raw = withinProject(view.center)
                view.center = followed(raw)
            }
            event.changes.forEach { it.consume() }
            if (pressed.isEmpty()) break
        }
        // When the fingers of a pinch leave one after the other, the last one must not scroll.
        val speed = if (hasZoomed) 0f else -velocity.calculateVelocity().x
        moving = scope.launch {
            if (abs(speed) > EdgeWidth.toPx()) fling(speed)
            settle()
        }
    }

    /** Moves the playhead with the view. Near a cut both stay on it. */
    private fun followed(position: Double): Double {
        val nearest = position.roundToLong()
        val frame = minOf(model.snap(nearest, view.framesIn(SnapDistance.toPx())), lastFrame())
        seek(frame)
        return if (frame == nearest) position else frame.toDouble()
    }

    private suspend fun fling(speed: Float) {
        var last = 0f
        AnimationState(0f, speed).animateDecay(splineBasedDecay(this)) {
            view.scrollBy(value - last)
            last = value
            val inside = withinProject(view.center)
            if (inside != view.center) cancelAnimation()
            view.center = inside
            seek(inside.roundToLong())
        }
    }

    /** Comes to rest at the start of a frame, because that is where every cut is. */
    private suspend fun settle() {
        seek(minOf(model.snap(view.center.roundToLong(), view.framesIn(SnapDistance.toPx())), lastFrame()))
        val (from, to) = view.center to model.frame.toDouble()
        AnimationState(0f).animateTo(1f, tween(SETTLE_MS)) { view.center = from + (to - from) * value }
        isMoving = false
    }

    private fun stop() {
        moving?.cancel()
        moving = null
        isMoving = false
    }

    private fun seek(frame: Long) {
        if (frame != model.frame) model.seek(frame)
    }

    private suspend fun AwaitPointerEventScope.hold(down: PointerInputChange, clip: Clip?, grip: Grip) {
        if (clip == null || model.drag != null) return
        finger = (currentEvent.changes.firstOrNull { it.id == down.id } ?: down).position.x
        held = finger - view.xOf(if (grip == Grip.END) clip.end else clip.start)
        isMoving = true
        model.startDrag(clip, grip)
        var isDone = false
        try {
            while (!isDone) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                // Android takes a touch away by consuming its end.
                if (change.isConsumed) break
                finger = change.position.x
                isDone = change.changedToUp()
                event.changes.forEach { it.consume() }
            }
        } finally {
            if (isDone) {
                dragToFinger()
                // If the drag has scrolled, the playhead comes along instead of jumping back.
                model.drop(playhead = view.center.roundToLong()) { isMoving = false }
            } else {
                model.cancelDrag()
                isMoving = false
            }
        }
    }

    /** Once per picture on the screen, so that holding still at a side keeps scrolling. */
    suspend fun followFinger() {
        var before = withFrameNanos { it }
        var (left, right) = finger to finger
        while (model.drag?.isDropped == false) {
            val now = withFrameNanos { it }
            val edge = EdgeWidth.toPx()
            // A finger that took hold near a side has to go further out before anything scrolls.
            left = minOf(maxOf(left, finger), edge)
            right = maxOf(minOf(right, finger), view.width - edge)
            val share = (minOf(finger - left, 0f) + maxOf(finger - right, 0f)) / edge
            if (share != 0f) {
                view.scrollBy(share.coerceIn(-1f, 1f) * EdgeSpeed.toPx() * (now - before) / 1_000_000_000f)
                view.center = view.center.coerceIn(0.0, maxOf(project.length, model.drag?.landing?.clip?.end ?: 0).toDouble())
            }
            before = now
            dragToFinger()
        }
    }

    private fun dragToFinger() = model.dragTo(view.nearestFrame(finger - held), view.framesIn(SnapDistance.toPx()))

    private fun lastFrame(): Long = maxOf(project.length - 1, 0)

    private fun withinProject(position: Double): Double = position.coerceIn(0.0, lastFrame().toDouble())

    fun widestFrame(): Float {
        val height = ClipHeight.roundToPx()
        return maxOf(WidestFrame.toPx(), project.assets.maxOfOrNull { Filmstrip.widthFor(it, height) }?.toFloat() ?: 0f)
    }

    private fun selectedClip(): Clip? = project.clips.firstOrNull { it.id == model.selected }

    private fun handleAt(x: Float): Grip? {
        val clip = selectedClip() ?: return null
        val (start, end, wide) = Triple(view.xOf(clip.start), view.xOf(clip.end), TouchTarget.toPx())
        return when (x) {
            in start - wide..start -> Grip.START
            in end..end + wide -> Grip.END
            else -> null
        }
    }

    /** The clip at [x], or a narrow one right next to it. */
    private fun clipAt(x: Float): Clip? = project.clips
        .minByOrNull { maxOf(view.xOf(it.start) - x, x - view.xOf(it.end), 0f) }
        ?.takeIf { clip ->
            val (start, end) = view.xOf(clip.start) to view.xOf(clip.end)
            val spare = maxOf(TouchTarget.toPx() - (end - start), 0f) / 2
            x in start - spare..end + spare
        }

    private companion object {
        const val SETTLE_MS = 120
    }
}

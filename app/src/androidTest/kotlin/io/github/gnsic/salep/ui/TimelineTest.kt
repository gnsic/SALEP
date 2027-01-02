// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import android.content.Intent
import android.graphics.Rect
import android.media.AudioManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gnsic.salep.MainActivity
import io.github.gnsic.salep.R
import io.github.gnsic.salep.core.Align
import io.github.gnsic.salep.core.Canvas
import io.github.gnsic.salep.core.Clip
import io.github.gnsic.salep.core.Command
import io.github.gnsic.salep.core.Font
import io.github.gnsic.salep.core.Grip
import io.github.gnsic.salep.core.Placement
import io.github.gnsic.salep.core.Project
import io.github.gnsic.salep.core.ProjectState
import io.github.gnsic.salep.core.ProjectStore
import io.github.gnsic.salep.core.SalepCoreException
import io.github.gnsic.salep.core.Text
import io.github.gnsic.salep.core.Timebase
import io.github.gnsic.salep.core.Track
import io.github.gnsic.salep.core.TrackKind
import io.github.gnsic.salep.media.Fixtures
import io.github.gnsic.salep.media.SoundFile
import io.github.gnsic.salep.media.VideoFile
import java.io.File
import java.io.IOException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Puts real fingers on the timeline of the real app.
 *
 * What an edit did is read from the project file, because an edit counts only once it is saved. The
 * project is opened from disk, so at first there is nothing to undo: if Undo is off again after one
 * tap, the gesture was one step.
 */
class TimelineTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val density = Fixtures.context.resources.displayMetrics.density
    private val root = File(Fixtures.context.filesDir, "projects")
    private var number = 0
    private lateinit var activity: MainActivity

    /** One clip of 90 frames. */
    @Before
    fun openProject() {
        root.deleteRecursively()
        ProjectStore(root).create("Touch", Timebase.FPS_30, Canvas(320, 180)).use { project ->
            number = project.number
            val info = VideoFile.open(Fixtures.context, Fixtures.uri("cfr")).use { it.read() }
            project.import(info.toJson(), info.index, 0)
        }
        open()
    }

    private fun open() {
        val start = Intent(Fixtures.context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        activity = instrumentation.startActivitySync(start) as MainActivity
        tap("Touch")
        find(CLIP)
    }

    /** 3 seconds for each clip. With only one, playback can end before the test has seen the screen. */
    private fun openLongProject(clips: Int = 4) {
        closeActivity()
        ProjectStore(root).open(number).use { project ->
            repeat(clips - 1) { project.insert(project.state.assets.single().id, 0) }
            assertEquals(clips * 90L, project.state.length)
        }
        open()
    }

    private fun closeActivity() {
        instrumentation.runOnMainSync { activity.finish() }
        instrumentation.waitForIdleSync()
        waitFor("closing the app") { true.takeIf { activity.isDestroyed } }
    }

    @After
    fun close() {
        closeActivity()
        root.deleteRecursively()
    }

    // Looking at the screen

    private fun nodes(from: AccessibilityNodeInfo?): Sequence<AccessibilityNodeInfo> = sequence {
        if (from == null) return@sequence
        yield(from)
        for (child in 0 until from.childCount) yieldAll(nodes(from.getChild(child)))
    }

    /** Setting the service info clears Android's cache. Without that, this can be what was there before. */
    private fun everything(): Sequence<AccessibilityNodeInfo> {
        automation.serviceInfo = automation.serviceInfo
        return nodes(automation.rootInActiveWindow)
    }

    private fun onScreen(name: String): AccessibilityNodeInfo? =
        everything().firstOrNull { it.contentDescription?.toString() == name || it.text?.toString() == name }

    private fun <T : Any> waitFor(what: String, look: () -> T?): T {
        val end = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (SystemClock.uptimeMillis() < end) {
            look()?.let { return it }
            SystemClock.sleep(100)
        }
        val seen = everything().mapNotNull { it.contentDescription ?: it.text }.toList()
        throw AssertionError("$what never happened. On screen: $seen. Saved: ${saved()}")
    }

    private fun find(name: String): Rect = waitFor("seeing $name") { onScreen(name) }.let { node ->
        Rect().also(node::getBoundsInScreen)
    }

    /** The name of a button is a node of its own, and only the button around it knows if it is disabled. */
    private fun isEnabled(name: String): Boolean = waitFor("seeing $name") { onScreen(name) }.let { node ->
        generateSequence(node) { it.parent }.all { it.refresh() && it.isEnabled }
    }

    // The project on disk

    private fun saved(): List<Clip>? = savedProject()?.clips

    /** Null while the file is being replaced. */
    private fun savedProject(): ProjectState? = try {
        Project.open(File(root, "$number/project.json").readBytes()).use { it.state() }
    } catch (_: SalepCoreException) {
        null
    } catch (_: IOException) {
        null
    }

    private fun waitForClips(what: String, isRight: (List<Clip>) -> Boolean): List<Clip> =
        waitFor(what) { saved()?.takeIf(isRight) }

    private fun checkOneUndoStep(before: List<Clip>) {
        waitFor("Undo being possible") { true.takeIf { isEnabled("Undo") } }
        tap("Undo")
        waitForClips("undoing") { it == before }
        waitFor("nothing being left to undo") { true.takeIf { !isEnabled("Undo") } }
    }

    // Fingers

    /** Each finger goes through its own places in a straight line. */
    private fun touch(vararg fingers: List<Pair<Float, Float>>, holdMs: Long = 0, stayMs: Long = 0) {
        val began = SystemClock.uptimeMillis()
        val ids = Array(fingers.size) { finger ->
            MotionEvent.PointerProperties().apply {
                id = finger
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }

        fun send(action: Int, count: Int, place: (List<Pair<Float, Float>>) -> Pair<Float, Float>) {
            val places = Array(count) { finger ->
                MotionEvent.PointerCoords().apply {
                    place(fingers[finger]).let { (toX, toY) ->
                        x = toX
                        y = toY
                    }
                    pressure = 1f
                    size = 1f
                }
            }
            val event = MotionEvent.obtain(
                began, SystemClock.uptimeMillis(), action, count, ids, places, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            assertTrue("the event was refused", automation.injectInputEvent(event, true))
            event.recycle()
        }

        val extra = { action: Int, finger: Int -> action or (finger shl MotionEvent.ACTION_POINTER_INDEX_SHIFT) }
        send(MotionEvent.ACTION_DOWN, 1) { it.first() }
        for (finger in 1 until fingers.size) send(extra(MotionEvent.ACTION_POINTER_DOWN, finger), finger + 1) { it.first() }
        SystemClock.sleep(holdMs)
        for (leg in 0 until fingers[0].size - 1) {
            for (step in 1..STEPS) {
                send(MotionEvent.ACTION_MOVE, fingers.size) { places ->
                    val (from, to) = places[leg] to places[leg + 1]
                    val share = step.toFloat() / STEPS
                    from.first + (to.first - from.first) * share to from.second + (to.second - from.second) * share
                }
                SystemClock.sleep(STEP_MS)
            }
        }
        // Without moving any more, so that nothing flies on after the finger is gone.
        for (wait in 0..stayMs / STEP_MS) {
            send(MotionEvent.ACTION_MOVE, fingers.size) { it.last() }
            SystemClock.sleep(STEP_MS)
        }
        for (finger in fingers.size - 1 downTo 1) {
            send(extra(MotionEvent.ACTION_POINTER_UP, finger), finger + 1) { it.last() }
        }
        send(MotionEvent.ACTION_UP, 1) { it.last() }
    }

    /** Tools that do not fit next to the others are further right. */
    private fun revealTool(name: String) {
        val tools = find("Tools")
        for (direction in listOf(-1, 1)) repeat(3) {
            if (onScreen(name) != null) return
            val (x, y) = tools.exactCenterX() to tools.exactCenterY()
            touch(listOf(x - direction * 100f.dp() to y, x + direction * 100f.dp() to y), stayMs = 100)
            instrumentation.waitForIdleSync()
        }
    }

    private fun tapTool(name: String) {
        revealTool(name)
        tap(name)
    }

    private fun tap(name: String) = find(name).let { at ->
        val place = at.exactCenterX() to at.exactCenterY()
        touch(listOf(place))
    }

    private fun dragBy(from: Rect, pixels: Float, holdMs: Long = 0, stayMs: Long = 200) {
        val (x, y) = from.exactCenterX() to from.exactCenterY()
        touch(listOf(x to y, x + pixels to y), holdMs = holdMs, stayMs = stayMs)
    }

    private fun Float.dp() = this * density

    private val whole get() = saved()!!

    // Playing

    /** What the timecode says. */
    private fun playhead(): Int = waitFor("seeing the time") {
        everything().firstNotNullOfOrNull { TIMECODE.matchEntire(it.text ?: "") }
    }.let { match -> match.groupValues.drop(1).map(String::toInt).let { (_, _, seconds, frames) -> seconds * 30 + frames } }

    // The tests

    @Test
    fun playbackRunsToTheEndAndStartsAgain() {
        openLongProject()
        tap("Play")
        find("Pause")
        waitFor("the playhead moving") { true.takeIf { playhead() in 1..358 } }
        // Nobody touches anything, so only the end can bring the button back.
        find("Play")
        assertEquals("the last frame", 359, playhead())
        tap("Play")
        waitFor("starting again") { true.takeIf { playhead() in 1..340 } }
        tap("Pause")
        find("Play")
        val at = playhead()
        SystemClock.sleep(300)
        assertEquals("it stays where it stopped", at, playhead())
    }

    @Test
    fun touchingTheTimelinePauses() {
        openLongProject()
        tap("Play")
        find("Pause")
        waitFor("the playhead moving") { true.takeIf { playhead() > 0 } }
        dragBy(find("Timeline"), 30f.dp())
        find("Play")
        val at = playhead()
        SystemClock.sleep(300)
        assertEquals("the finger decides where the playhead is", at, playhead())
    }

    @Test
    fun splittingWhilePlayingGoesOnPlaying() {
        openLongProject()
        tap("Play")
        waitFor("the playhead moving") { true.takeIf { playhead() > 5 } }
        tap("Split")
        val clips = waitForClips("splitting") { it.size == 5 }
        assertEquals("nothing moves", 360, clips.sumOf { it.length })
        // It reaches the end on its own.
        find("Play")
        assertEquals("the last frame", 359, playhead())
    }

    private fun changeRate(from: String, to: String) {
        tapTool("$from fps")
        tap(to)
        tap("Change frame rate")
    }

    @Test
    fun changingTheFrameRateIsOneStep() {
        val before = whole
        repeat(2) { tap("Next frame") }
        find("00:00:00:02")
        val place = find(CLIP)
        changeRate("30", "60")
        assertEquals("the same three seconds", 180, waitForClips("changing the rate") { it != before }.single().length)
        find("60 fps")
        find("00:00:00:04")
        waitFor("the clip staying in its place") {
            true.takeIf { find(CLIP).let { abs(it.left - place.left) <= 2 && abs(it.right - place.right) <= 2 } }
        }
        checkOneUndoStep(before)
        find("30 fps")
        find("00:00:00:02")
    }

    @Test
    fun aRateThatIsTooSlowForAClipIsRefused() {
        repeat(2) { tap("Next frame") }
        find("00:00:00:02")
        tap("Split")
        waitForClips("splitting") { it.size == 2 }
        tap("Next frame")
        find("00:00:00:03")
        waitFor("being able to split") { true.takeIf { isEnabled("Split") } }
        tap("Split")
        val before = waitForClips("splitting again") { it.size == 3 }
        // The clip in the middle has one frame, from 1.6 to 2.4 at 24 fps.
        changeRate("30", "24")
        find(Fixtures.context.getString(R.string.problem_clip_too_short))
        assertEquals(before, whole)
        tap("Cancel")
        find("30 fps")
    }

    /** Playback counts frames, and they are others afterwards. */
    @Test
    fun anotherFrameRatePauses() {
        openLongProject()
        tap("Play")
        waitFor("the playhead moving") { true.takeIf { playhead() > 0 } }
        changeRate("30", "24")
        find("24 fps")
        find("Play")
        assertEquals(4 * 72L, whole.sumOf { it.length })
        tap("Play")
        find("Pause")
        tap("Undo")
        find("30 fps")
        find("Play")
    }

    @Test
    fun leavingTheAppPauses() {
        openLongProject(clips = 12)
        val audio = Fixtures.context.getSystemService(AudioManager::class.java)
        tap("Play")
        val began = SystemClock.uptimeMillis()
        waitFor("sound") { true.takeIf { audio.isMusicActive } }
        instrumentation.runOnMainSync { activity.moveTaskToBack(true) }
        waitFor("silence") { true.takeIf { !audio.isMusicActive } }
        assertTrue("it only stopped at the end", SystemClock.uptimeMillis() - began < 30_000)
    }

    @Test
    fun draggingTheEndTrimsInOneStep() {
        val before = whole
        val place = find(CLIP)
        tap(CLIP)
        find("End of clip")
        assertEquals("selecting a clip moved it", place, find(CLIP))
        val frame = place.width() / 90f
        // Only touching a handle keeps the clip selected, so that it can still be dragged.
        tap("End of clip")
        dragBy(find("End of clip"), -30 * frame)
        val clip = waitForClips("trimming the end") { it != before }.single()
        assertEquals("only the end moves", 0L to 0L, clip.start to clip.sourceIn)
        // The finger has to move a little before it counts as a drag.
        assertTrue("$clip", clip.length in 60L..72L)
        checkOneUndoStep(before)
    }

    @Test
    fun draggingTheStartTrimsInOneStep() {
        val before = whole
        tap(CLIP)
        val frame = find(CLIP).width() / 90f
        dragBy(find("Start of clip"), 30 * frame)
        val clip = waitForClips("trimming the start") { it != before }.single()
        assertEquals("the pictures stay where they are", clip.start, clip.sourceIn)
        assertEquals("the end stays", 90, clip.end)
        assertTrue("$clip", clip.start in 18L..30L)
        checkOneUndoStep(before)
    }

    @Test
    fun holdingAClipMovesItInOneStep() {
        val before = whole
        dragBy(find(CLIP), 120f.dp(), holdMs = HOLD_MS)
        val clip = waitForClips("moving") { it != before }.single()
        assertEquals("only the start changes", before.single().copy(start = clip.start), clip)
        assertTrue("$clip", clip.start > 20)
        checkOneUndoStep(before)
    }

    @Test
    fun holdingAClipAtTheSideScrolls() {
        val before = whole
        val (clip, timeline) = find(CLIP) to find("Timeline")
        val visible = 90L * timeline.width() / clip.width()
        dragBy(clip, timeline.right - 8 - clip.exactCenterX(), holdMs = HOLD_MS, stayMs = 1_500)
        val moved = waitForClips("moving far") { it != before }.single()
        assertTrue("$moved, and $visible frames are visible", moved.start > visible)
        checkOneUndoStep(before)
    }

    /** With gesture navigation, the same movement elsewhere on the screen means "back". */
    @Test
    fun draggingFromTheEdgeOfTheScreenScrolls() {
        val (timeline, y) = find("Timeline").let { it to it.exactCenterY() }
        val edge = timeline.right - 2f
        touch(listOf(edge to y, edge - 60f.dp() to y), stayMs = 300)
        waitFor("scrolling") { true.takeIf { onScreen("Timeline") != null && onScreen("00:00:00:00") == null } }
    }

    @Test
    fun twoFingersZoomToSingleFrames() {
        val timeline = find("Timeline")
        val (x, y) = timeline.exactCenterX() to find(CLIP).exactCenterY()
        repeat(4) {
            touch(listOf(x - 40f.dp() to y, x - 170f.dp() to y), listOf(x + 40f.dp() to y, x + 170f.dp() to y))
        }
        find("00:00:00:00")

        // A frame is 100 dp wide now. Each thumbnail shows the number of its own frame.
        for (first in listOf(0, 1)) {
            waitFor("seeing frames ${first}, ${first + 1}") {
                val screen = automation.takeScreenshot() ?: return@waitFor null
                val top = find(CLIP).top
                val seen = listOf(0, 1).map { Fixtures.numberIn(screen, (x + it * 100f.dp()).toInt(), top, 99.5f.dp().toInt(), 56f.dp().toInt()) }
                true.takeIf { seen == listOf(first, first + 1) }
            }
            if (first == 0) {
                val from = x + 60f.dp()
                touch(listOf(from to y, from - 110f.dp() to y), stayMs = 300)
                find("00:00:00:01")
            }
        }
        assertEquals("looking changed the project", 1, whole.size)
    }

    @Test
    fun theOtherEditsWorkToo() {
        val before = whole
        val timeline = find("Timeline")
        // Scrolls about a third of the clip away.
        dragBy(timeline, -find(CLIP).width() / 3f, stayMs = 300)
        waitFor("being able to split") { true.takeIf { isEnabled("Split") } }
        tap("Split")
        val (first, second) = waitForClips("splitting") { it.size == 2 }
        assertEquals(listOf(0L, first.end, 90L), listOf(first.start, second.start, second.end))
        assertEquals("the cut hides no frame", first.length, second.sourceIn)
        checkOneUndoStep(before)
        tap("Redo")
        waitForClips("redoing") { it.size == 2 }
        // An edit is saved before it is shown. Until then, the first clip is still the whole one.
        find(SECOND_CLIP)

        // Without the first clip there is a gap, and its video fits in there again.
        tap(CLIP)
        tap("Delete")
        waitForClips("deleting") { it == listOf(second) }
        waitFor("the deleted clip leaving the screen") { true.takeIf { onScreen("Delete") == null } }
        dragBy(find("Timeline"), timeline.width() / 2f, stayMs = 300)
        find("00:00:00:00")
        tap("Add video")
        tap("cfr.mp4")
        val filled = waitForClips("filling the gap") { it.size == 2 }
        assertEquals(listOf(0L, second.start), listOf(filled[0].start, filled[0].end))
        find(SECOND_CLIP)

        tap(CLIP)
        tap("Fill")
        waitForClips("filling the canvas") { it[0].fills && !it[1].fills }
        tapTool("Delete and close gap")
        waitForClips("closing the gap") { it == listOf(second.copy(start = 0)) }
    }

    // Layers

    /** A text from 0 to 60 and a sound of three seconds, over and under the clip. */
    private fun openLayers() {
        closeActivity()
        ProjectStore(root).open(number).use { project ->
            val text = Text("Words", Font.SANS, 200_000, 0xFFFFFF, Align.CENTER)
            project.apply(Command.addText(text, 0))
            val sound = Fixtures.wav("tone.wav", ShortArray(48_000 * 6) { if (it / 100 % 2 == 0) 3_000 else -3_000 })
            project.importToLayer(SoundFile.read(Fixtures.context, sound).toJson(), null, 0)
            val clip = project.state.tracks.last().clips.single()
            project.apply(Command.drop(clip.id, Grip.END, 60))
        }
        open()
    }

    private val layers get() = savedProject()!!.tracks

    private fun waitForLayers(what: String, isRight: (List<Track>) -> Boolean): List<Track> =
        waitFor(what) { savedProject()?.tracks?.takeIf(isRight) }

    private fun checkOneStep(before: List<Track>) {
        waitFor("Undo being possible") { true.takeIf { isEnabled("Undo") } }
        tap("Undo")
        waitForLayers("undoing") { it == before }
        waitFor("nothing being left to undo") { true.takeIf { !isEnabled("Undo") } }
    }

    @Test
    fun oneLayerNeedsNoMoreRoomThanBefore() {
        val height = find("Timeline").height()
        assertTrue("$height", abs(height - 96f.dp()) <= 2)
        assertEquals("there is nothing to put in order", null, onScreen("Layers"))
    }

    @Test
    fun layersAreRowsInTheirOrder() {
        openLayers()
        val (text, video, sound) = listOf(TEXT, CLIP, SOUND).map(::find)
        assertTrue("$text, $video, $sound", text.bottom < video.top && video.bottom < sound.top)
        for (row in listOf(text, video, sound)) assertTrue("${row.height()}", row.height() + 1 >= 48f.dp())
        assertEquals("they start together", setOf(text.left), setOf(text.left, video.left, sound.left))
    }

    @Test
    fun eachLayerIsEditedOnItsOwn() {
        openLayers()
        val before = layers
        tap(TEXT)
        find("Edit text")
        // Not as far as the side, where the timeline would scroll too. The first few pixels don't count.
        dragBy(find("End of clip"), find(TEXT).width() / 4f)
        val longer = waitForLayers("trimming the text") { it != before }
        val length = longer.last().clips.single().length
        assertTrue("$length", length in 62..76)
        assertEquals("nothing else changes", before.dropLast(1), longer.dropLast(1))
        checkOneStep(before)

        dragBy(find(SOUND), 100f.dp(), holdMs = HOLD_MS)
        val moved = waitForLayers("moving the sound") { it != before }
        assertTrue(moved.first().clips.single().start > 10)
        assertEquals("nothing else changes", before.drop(1), moved.drop(1))
        checkOneStep(before)
    }

    /** The one that is selected, and otherwise the one of the lowest video layer. */
    @Test
    fun splitCutsTheSelectedClip() {
        openLayers()
        val before = layers
        repeat(2) { tap("Next frame") }
        find("00:00:00:02")
        tap(TEXT)
        find("Edit text")
        tap("Split")
        val split = waitForLayers("splitting the text") { it != before }
        assertEquals(listOf(1, 1, 2), split.map { it.clips.size })
        assertEquals(listOf(2L, 58L), split.last().clips.map { it.length })
        checkOneStep(before)
        find(TEXT)
        if (onScreen("Edit text") != null) tap(TEXT)
        waitFor("nothing being selected") { true.takeIf { onScreen("Edit text") == null } }
        tap("Split")
        assertEquals(listOf(1, 2, 1), waitForLayers("splitting the video") { it != before }.map { it.clips.size })
    }

    @Test
    fun aTextIsAddedAndChanged() {
        val before = layers
        tapTool("Add layer")
        tap("Text")
        find("Words")
        assertFalse("there is nothing to add yet", isEnabled("Add text"))
        tap("Serif")
        tap("Yellow")
        // The caption has the same name, so this looks for the field.
        val field = Rect().also { everything().first { it.isEditable }.getBoundsInScreen(it) }
        touch(listOf(field.exactCenterX() to field.exactCenterY()))
        waitFor("the cursor") { true.takeIf { everything().any { it.isEditable && it.isFocused } } }
        instrumentation.sendStringSync("hello")
        waitFor("being able to add it") { true.takeIf { isEnabled("Add text") } }
        // The keyboard is open now. The buttons have to be above it.
        var place = find("Add text")
        waitFor("the window standing still") {
            SystemClock.sleep(300)
            val before = place
            place = find("Add text")
            true.takeIf { place == before }
        }
        tap("Add text")
        val added = waitForLayers("adding the text") { it != before }
        val text = added.last().clips.single().text!!
        assertEquals("hello", text.text.lowercase())
        assertEquals(Font.SERIF to 0xFFD54F, text.font to text.color)
        // It is selected, so its tools are there.
        tap("Edit text")
        tap("Left")
        tap("Save")
        val changed = waitForLayers("changing the text") { it != added }
        assertEquals(text.copy(align = Align.LEFT), changed.last().clips.single().text)
    }

    @Test
    fun layersAreOrderedMixedAndDeleted() {
        openLayers()
        val before = layers
        tapTool("Layers")
        tap("Move Video: cfr.mp4 up")
        waitForLayers("the video being on top") { tracks -> tracks.map { it.kind } == listOf(TrackKind.AUDIO, TrackKind.TEXT, TrackKind.VIDEO) }
        waitFor("being at the top") { true.takeIf { !isEnabled("Move Video: cfr.mp4 up") } }

        val volume = find("Volume of Sound: tone.wav")
        touch(listOf(volume.exactCenterX() to volume.exactCenterY(), volume.left + 1f to volume.exactCenterY()), stayMs = 200)
        waitForLayers("silence") { it.first().volume == 0 }
        find("Volume 0%")

        tap("Delete Text: Words")
        waitForLayers("deleting the text") { tracks -> tracks.map { it.kind } == listOf(TrackKind.AUDIO, TrackKind.VIDEO) }
        tap("Close")
        for (step in 1..3) {
            waitFor("Undo being possible") { true.takeIf { isEnabled("Undo") } }
            val now = layers
            tap("Undo")
            waitForLayers("undoing step $step") { it != now }
        }
        assertEquals(before, layers)
        waitFor("nothing being left to undo") { true.takeIf { !isEnabled("Undo") } }
    }

    @Test
    fun fingersMoveAndScaleThePicture() {
        openLayers()
        val before = layers
        val preview = find("Preview")
        val (x, y) = preview.exactCenterX() to preview.exactCenterY()
        // Without a selected clip there is nothing to move.
        touch(listOf(x to y, x + 60f.dp() to y), stayMs = 100)
        assertEquals(before, layers)

        tap(TEXT)
        find("Edit text")
        touch(listOf(x to y, x + preview.width() / 4f to y + preview.height() / 4f), stayMs = 100)
        val moved = waitForLayers("moving the text") { it != before }
        val placement = moved.last().clips.single().placement
        // The first bit of the way only shows that it is a drag.
        assertTrue("$placement", placement.offsetX in 150_000..250_000 && placement.offsetY in 100_000..250_000)
        assertEquals("its size stays", 1_000_000, placement.scale)
        assertEquals("nothing else changes", before.dropLast(1), moved.dropLast(1))
        checkOneStep(before)

        touch(listOf(x - 80f.dp() to y, x - 40f.dp() to y), listOf(x + 80f.dp() to y, x + 40f.dp() to y), stayMs = 100)
        val scale = waitForLayers("making the text smaller") { it != before }.last().clips.single().placement.scale
        assertTrue("$scale", scale in 450_000..650_000)
        checkOneStep(before)
    }

    /** The line between two fingers turns by [degrees], clockwise. */
    private fun twist(x: Float, y: Float, degrees: Int, far: Float = 90f.dp()) {
        val places = (0..degrees / 15).map { it * 15 * PI / 180 }
        touch(
            places.map { x + (cos(it) * far).toFloat() to y + (sin(it) * far).toFloat() },
            places.map { x - (cos(it) * far).toFloat() to y - (sin(it) * far).toFloat() },
            stayMs = 100,
        )
    }

    private val title get() = layers.last().clips.single()

    /** Waits until the text has changed. */
    private fun waitForTitle(what: String, isRight: (Clip) -> Boolean): Clip =
        waitForLayers(what) { it.lastOrNull()?.clips?.singleOrNull()?.let(isRight) == true }.last().clips.single()

    private fun openTransform() {
        openLayers()
        tap(TEXT)
        find("Edit text")
        tapTool("Transform")
        find("More X")
    }

    @Test
    fun twoFingersTurnThePicture() {
        openLayers()
        val before = layers
        val (x, y) = find("Preview").let { it.exactCenterX() to it.exactCenterY() }
        tap(TEXT)
        find("Edit text")
        twist(x, y, degrees = 60)
        val turned = waitForLayers("turning the text") { it != before }.last().clips.single().placement
        // The first few degrees only show that it is a twist. Then it comes near 45 or 60 degrees.
        assertTrue("$turned", turned.angle in 45_000..60_000)
        assertTrue("it stays in its place: $turned", abs(turned.offsetX) < 20_000 && abs(turned.offsetY) < 20_000)
        assertTrue("its size stays: $turned", turned.scale in 950_000..1_050_000)
        checkOneStep(before)
    }

    /** One step to the right is exactly one pixel of the 320, however often, and all of it is one edit. */
    @Test
    fun theTransformPanelIsExact() {
        openTransform()
        val before = layers
        tap("More X")
        assertEquals(Placement(false, 3_125, 0, 1_000_000), waitForTitle("one pixel to the right") { it != before.last().clips.single() }.placement)
        find("1 px")
        tap("0.1")
        tap("Less X")
        find("0.9 px")
        assertEquals(2_813, waitForTitle("a tenth to the left") { it.placement.offsetX != 3_125 }.placement.offsetX)
        repeat(2) { tap("Undo") }
        waitForLayers("undoing both") { it == before }

        // Holding repeats, and is still one step.
        find("0 px")
        tap("10")
        val more = find("More Y")
        touch(listOf(more.exactCenterX() to more.exactCenterY()), holdMs = 1_500)
        val down = waitForTitle("moving down") { it.placement.offsetY != 0 }.placement.offsetY
        assertTrue("$down", down >= 3 * 55_555)
        checkOneStep(before)

        tap("X: 0 px")
        typeNumber("40.5", isNegative = true)
        assertEquals("40.5 of 320 pixels", -126_562, waitForTitle("typing X") { it.placement.offsetX != 0 }.placement.offsetX)
        tap("Rotation")
        tap("Angle: 0°")
        typeNumber("370.25")
        assertEquals(370_250, waitForTitle("typing the angle") { it.placement.angle != 0 }.placement.angle)
        tap("Size")
        tap("Size: 100%")
        typeNumber("62.5")
        assertEquals(625_000, waitForTitle("typing the size") { it.placement.scale != 1_000_000 }.placement.scale)
        tap("Close")
        find("Edit text")
        repeat(3) {
            val now = layers
            waitFor("Undo being possible") { true.takeIf { isEnabled("Undo") } }
            tap("Undo")
            waitForLayers("undoing") { it != now }
        }
        assertEquals(before, layers)
    }

    private fun typeNumber(digits: String, isNegative: Boolean = false) {
        waitFor("the cursor") { true.takeIf { everything().any { it.isEditable && it.isFocused } } }
        instrumentation.sendStringSync(digits)
        if (isNegative) tap("±")
        tap("Set")
        waitFor("the window closing") { true.takeIf { onScreen("Set") == null } }
    }

    @Test
    fun keysAreAddedEditedMovedAndDeleted() {
        openTransform()
        val before = layers
        assertFalse("there are no other keys", isEnabled("Next key") || isEnabled("Previous key"))
        tap("Add key")
        waitForTitle("adding a key") { it.keys == listOf(0L) }
        find("Delete key")
        // Keys cover a part of their own clip, so this measures another one.
        val frame = find(CLIP).width() / 90f
        // Far enough away that a finger can tell both keys apart.
        dragBy(find("Timeline"), -30 * frame, stayMs = 300)
        find("Add key")
        val at = playhead().toLong()
        tap("10")
        tap("More X")
        // What has keys gets another one here. What has none doesn't.
        val moved = waitForTitle("a second key") { it.keys.size == 2 }
        assertEquals(listOf(0L, at) to 0, moved.keys to moved.placement.angle)
        find("10 px")
        tap("Previous key")
        find("00:00:00:00")
        find("0 px")

        tap("Curve: Steady")
        tap("Smooth")
        find("Curve: Smooth")
        val smooth = layers

        // Holding a diamond picks it up, and a tap goes to it.
        dragBy(find("Key at ${code(at)}"), 12 * frame, holdMs = HOLD_MS)
        val later = waitForTitle("moving the key") { it.keys.getOrNull(1) != at }.keys
        assertEquals("the other one stays", 0L, later[0])
        assertTrue("$at, $later", later[1] in at + 8..at + 14)
        tap("Key at ${code(later[1])}")
        find(code(later[1]))
        find("10 px")
        tap("Undo")
        waitForLayers("moving it back") { it == smooth }

        tap("Key at 00:00:00:00")
        find("00:00:00:00")
        tap("Delete key")
        waitForTitle("deleting a key") { it.keys == listOf(at) }
        find("10 px")
        // Deleting the key, the curve, the second key and the first one. Only the file shows the curve.
        for (step in 1..4) {
            val now = file()
            waitFor("Undo being possible") { true.takeIf { isEnabled("Undo") } }
            tap("Undo")
            waitFor("undoing step $step") { true.takeIf { file() != now } }
        }
        waitForLayers("everything being as before") { it == before }
        waitFor("nothing being left to undo") { true.takeIf { !isEnabled("Undo") } }
    }

    /** The project file as text, once all of it is there. */
    private fun file(): String = waitFor("reading the project") {
        try {
            File(root, "$number/project.json").readBytes().also { Project.open(it).close() }.decodeToString()
        } catch (_: SalepCoreException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    /** What the timecode says at a frame. */
    private fun code(frame: Long) = "00:00:%02d:%02d".format(frame / 30, frame % 30)

    private companion object {
        const val TEXT = "Text 1, Words"
        const val SOUND = "Sound 1, tone.wav"
        val TIMECODE = Regex("(\\d\\d):(\\d\\d):(\\d\\d):(\\d\\d)")
        const val CLIP = "Clip 1, cfr.mp4"
        const val SECOND_CLIP = "Clip 2, cfr.mp4"
        const val TIMEOUT_MS = 20_000L
        const val HOLD_MS = 900L
        const val STEPS = 12
        const val STEP_MS = 16L
    }
}

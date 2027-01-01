// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import androidx.core.net.toUri
import io.github.gnsic.salep.core.Asset
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.IOException

/** The export has stopped. [frame] is where, if it was because of one frame. */
class ExportException(val code: String, message: String, cause: Throwable? = null, val frame: Long? = null) :
    IOException(message, cause) {
    companion object {
        /** A frame cannot be shown, because its video is gone or cannot be decoded. */
        const val MISSING = "exportMissing"

        /** The phone's encoder failed. */
        const val ENCODING = "exportEncoding"

        /** The chosen file is a video that the project needs. */
        const val SOURCE = "exportSource"

        /** The file reached 4 GB, and the phone or the card cannot go further. */
        const val TOO_LARGE = "exportTooLarge"
    }
}

/**
 * The file that was chosen for an export. Throws [IOException] if it cannot be written.
 *
 * From [clear] on, the app remembers it until [finish] or [discard]. If Android ends the app before
 * that, [cleanUp] removes what is left of it.
 */
class ExportFile(private val context: Context, private val uri: Uri) : Closeable {
    private val file: ParcelFileDescriptor = open(context, uri, "rw")

    /** Whether there is nothing in it that somebody could still need. */
    private var isDisposable = file.statSize == 0L

    val descriptor: FileDescriptor get() = file.fileDescriptor

    val name: String get() = displayName(context, uri)

    /**
     * The picker also lets you replace an older file. The same video can have several addresses,
     * so a file that is as long as one of [assets] to the byte counts as that video.
     */
    fun refuseIfIn(assets: List<Asset>) {
        if (isDisposable) return
        for (asset in assets) {
            val length = try {
                open(context, asset.uri.toUri(), "r").use { it.statSize }
            } catch (_: IOException) {
                continue
            }
            if (asset.uri == uri.toString() || length == file.statSize) {
                throw ExportException(ExportException.SOURCE, "$uri is ${asset.uri}")
            }
        }
    }

    fun clear() {
        remember(context, uri)
        isDisposable = true
        system { Os.ftruncate(descriptor, 0) }
    }

    /** Waits until everything is really stored, and looks whether it is all there. */
    fun finish() {
        system { Os.fsync(descriptor) }
        val isComplete = open(context, uri, "r").use { Mp4Start.isComplete(FileInputStream(it.fileDescriptor).channel) }
        if (!isComplete) throw IOException("$uri is not complete")
        forget(context, uri)
    }

    /** Removes the file, unless it is an older one that is still whole. */
    fun discard() {
        if (!isDisposable) return
        delete(context, uri)
        forget(context, uri)
    }

    override fun close() = file.close()

    private fun system(call: () -> Unit) = try {
        call()
    } catch (error: ErrnoException) {
        throw IOException("Cannot write $uri", error)
    }

    companion object {
        private const val ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

        private fun unfinished(context: Context) = File(context.filesDir, "unfinished-export")

        /** Removes what is left of an export that never ended. Returns whether there was one. */
        fun cleanUp(context: Context): Boolean {
            val note = unfinished(context)
            if (!note.exists()) return false
            val uri = note.readText().toUri()
            delete(context, uri)
            forget(context, uri)
            return true
        }

        private fun remember(context: Context, uri: Uri) {
            unfinished(context).writeText(uri.toString())
            try {
                // Otherwise the file could not be removed after a restart.
                context.contentResolver.takePersistableUriPermission(uri, ACCESS)
            } catch (_: SecurityException) {
                // Not every app that keeps files allows this.
            }
        }

        /** The app keeps no access to finished videos. */
        private fun forget(context: Context, uri: Uri) {
            unfinished(context).delete()
            try {
                context.contentResolver.releasePersistableUriPermission(uri, ACCESS)
            } catch (_: SecurityException) {
                // It never had any.
            }
        }

        private fun delete(context: Context, uri: Uri) {
            try {
                DocumentsContract.deleteDocument(context.contentResolver, uri)
            } catch (_: Exception) {
                // Each place that keeps files fails in its own way, and there is nothing else to try.
            }
        }

        private fun open(context: Context, uri: Uri, mode: String): ParcelFileDescriptor = try {
            context.contentResolver.openFileDescriptor(uri, mode) ?: throw IOException("Nothing at $uri")
        } catch (error: SecurityException) {
            throw IOException("No access to $uri", error)
        } catch (error: IllegalArgumentException) {
            throw IOException("No file at $uri", error)
        }
    }
}

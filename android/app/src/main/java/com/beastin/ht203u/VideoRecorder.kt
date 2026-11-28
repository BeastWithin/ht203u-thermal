/*
 * Copyright (C) 2026 Beastin
 *
 * This file is part of ht203u-thermal.
 *
 * ht203u-thermal is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version. It is distributed WITHOUT ANY WARRANTY; see the LICENSE file.
 */
package com.beastin.ht203u

import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import java.io.IOException

/**
 * Records the colour thermal view to an H.264 MP4 in Movies/HT-203U.
 *
 * Frames are drawn onto the encoder's input Surface, so the encoder does the compression and
 * MediaMuxer writes the file. Everything here runs on the UI thread.
 */
class VideoRecorder(
    private val resolver: ContentResolver,
    val width: Int,
    val height: Int,
    private val fps: Int,
) {
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private val info = MediaCodec.BufferInfo()
    private val paint = Paint().apply { isFilterBitmap = false }

    val isRecording: Boolean
        get() = codec != null

    /** Starts recording to a new file. Returns false if the file or encoder could not be set up. */
    fun start(fileName: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/HT-203U")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val newUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = enc
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = enc.createInputSurface()
            enc.start()
            val fd = resolver.openFileDescriptor(newUri, "rw") ?: throw IOException("no file descriptor")
            pfd = fd
            muxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            uri = newUri
            trackIndex = -1
            muxerStarted = false
            return true
        } catch (e: Exception) {
            releaseAll()
            resolver.delete(newUri, null, null)
            return false
        }
    }

    /** Draws one frame (the bitmap plus an overlay) into the video. Returns false if the write failed. */
    fun drawFrame(src: Bitmap, overlay: (Canvas) -> Unit): Boolean {
        val s = surface ?: return false
        return try {
            val canvas = s.lockCanvas(null)
            try {
                canvas.drawBitmap(src, null, Rect(0, 0, width, height), paint)
                overlay(canvas)
            } finally {
                s.unlockCanvasAndPost(canvas)
            }
            drain(endOfStream = false)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Finishes the file and returns its URI, or null if nothing usable was written. */
    fun stop(): Uri? {
        val finished = uri ?: return null
        var ok = true
        try {
            drain(endOfStream = true)
        } catch (e: Exception) {
            ok = false
        }
        val wasStarted = muxerStarted
        releaseAll()
        uri = null
        return if (ok && wasStarted) {
            resolver.update(finished, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            finished
        } else {
            resolver.delete(finished, null, null)
            null
        }
    }

    private fun drain(endOfStream: Boolean) {
        val enc = codec ?: return
        if (endOfStream) enc.signalEndOfInputStream()
        var waits = 0
        while (true) {
            val index = enc.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return
                if (++waits > 300) return   // about 3 s with no output: give up instead of hanging
                continue
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val m = muxer ?: return
                trackIndex = m.addTrack(enc.outputFormat)
                m.start()
                muxerStarted = true
                continue
            }
            if (index < 0) continue
            val buf = enc.getOutputBuffer(index)
            if (buf != null && muxerStarted && info.size > 0 &&
                (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
            ) {
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                muxer?.writeSampleData(trackIndex, buf, info)
            }
            enc.releaseOutputBuffer(index, false)
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
        }
    }

    private fun releaseAll() {
        try { codec?.stop() } catch (_: Exception) { }
        codec?.release()
        codec = null
        surface?.release()
        surface = null
        try { if (muxerStarted) muxer?.stop() } catch (_: Exception) { }
        muxer?.release()
        muxer = null
        try { pfd?.close() } catch (_: Exception) { }
        pfd = null
        muxerStarted = false
    }
}

package com.ADR20770.exifscrubberspoofer

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

/**
 * Vollbild-Medienbetrachter für Bilder und Videos im Tresor.
 *
 * - Bilder werden entschlüsselt, im RAM dekodiert und in einer zoombaren Ansicht angezeigt.
 * - Videos laufen über MediaPlayer + MediaDataSource direkt aus dem EXV2-Container (streaming,
 *   chunkweise authentifiziert entschlüsselt), ohne entschlüsselte Temporärdatei.
 */
class VaultViewerOverlay(
    private val activity: AppCompatActivity,
    private val openEditor: (VaultEntry) -> Unit,
    private val onEntriesChanged: () -> Unit,
    private val onShowFileInfo: (File, VaultFileInfo, Int?) -> Unit
) {

    companion object {
        private const val TAG = "VaultViewerOverlay"
        private val SEEK_MAX = 1000
    }

    private val container: View = activity.findViewById(R.id.vaultViewerContainer)
    private val btnBack: ImageButton = activity.findViewById(R.id.viewerBack)
    private val titleLabel: TextView = activity.findViewById(R.id.viewerTitle)
    private val metaLabel: TextView = activity.findViewById(R.id.viewerMeta)
    private val btnInfo: ImageButton = activity.findViewById(R.id.viewerInfo)
    private val btnExport: ImageButton = activity.findViewById(R.id.viewerExport)
    private val btnDelete: ImageButton = activity.findViewById(R.id.viewerDelete)
    private val imageView: ZoomableImageView = activity.findViewById(R.id.viewerImageView)
    private val videoView: ZoomableTextureView = activity.findViewById(R.id.viewerVideoView)
    private val loading: ProgressBar = activity.findViewById(R.id.viewerLoading)
    private val errorLabel: TextView = activity.findViewById(R.id.viewerError)
    private val playPause: ImageButton = activity.findViewById(R.id.viewerPlayPause)
    private val hint: TextView = activity.findViewById(R.id.viewerHint)
    private val videoBar: View = activity.findViewById(R.id.viewerVideoBar)
    private val positionLabel: TextView = activity.findViewById(R.id.viewerPosition)
    private val seekBar: SeekBar = activity.findViewById(R.id.viewerSeekBar)
    private val durationLabel: TextView = activity.findViewById(R.id.viewerDuration)
    private val bottomBar: View = activity.findViewById(R.id.viewerBottomBar)
    private val btnEdit: MaterialButton = activity.findViewById(R.id.viewerEditButton)

    private val handler = Handler(Looper.getMainLooper())

    private var generation = 0
    private var entryRef: VaultEntry? = null
    private var infoRef: VaultFileInfo? = null
    private var imageBitmap: Bitmap? = null

    private var viewerIsVideo = false
    private var player: MediaPlayer? = null
    private var dataSource: MediaDataSource? = null
    private var videoSurface: Surface? = null
    private var videoSurfaceReady = false
    private var videoSurfaceAttached = false
    private var videoPrepared = false
    private var videoDuration = 0
    private var videoPendingPlay = false
    private var seekDragging = false

    val isOpen: Boolean get() = container.visibility == View.VISIBLE

    private val ticker = object : Runnable {
        override fun run() {
            if (!viewerIsVideo) return
            val mp = player ?: return
            try {
                val dur = videoDuration
                if (dur > 0 && !seekDragging) {
                    val pos = mp.currentPosition.coerceIn(0, dur)
                    positionLabel.text = formatTime(pos)
                    seekBar.progress = ((pos.toLong() * SEEK_MAX) / dur).toInt().coerceIn(0, SEEK_MAX)
                }
                if (mp.isPlaying) handler.postDelayed(this, 400)
            } catch (_: Exception) {
            }
        }
    }

    private val textureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
            if (!viewerIsVideo) return
            try {
                videoSurface?.release()
                videoSurface = Surface(surfaceTexture)
                videoSurfaceReady = true
                attachSurfaceIfPossible()
                maybeShowVideoReady()
            } catch (e: Exception) {
                Log.e(TAG, "Video surface creation failed", e)
                showError(R.string.vault_viewer_video_failed)
            }
        }

        override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
            videoView.resetZoom()
        }

        override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
            videoSurfaceReady = false
            videoSurfaceAttached = false
            try {
                player?.setSurface(null)
            } catch (_: Exception) {
            }
            try {
                videoSurface?.release()
            } catch (_: Exception) {
            }
            videoSurface = null
            return true
        }

        override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {}
    }

    init {
        btnBack.setOnClickListener { close() }
        btnInfo.setOnClickListener {
            val entry = entryRef
            val info = infoRef
            if (entry != null && info != null) onShowFileInfo(entry.file, info, null)
        }
        btnExport.setOnClickListener {
            val entry = entryRef
            if (entry != null && VaultManager.isUnlocked()) {
                (activity as? VaultActivity)?.launchExportDialog(entry.file)
            }
        }
        btnDelete.setOnClickListener { confirmDelete() }
        btnEdit.setOnClickListener {
            val entry = entryRef
            if (entry != null && VaultManager.isUnlocked()) {
                close()
                openEditor(entry)
            }
        }
        playPause.setOnClickListener { toggleVideoPlayback() }
        videoView.onSingleTap = { toggleVideoPlayback() }

        seekBar.max = SEEK_MAX
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && viewerIsVideo && videoDuration > 0) {
                    positionLabel.text = formatTime((videoDuration.toLong() * progress / SEEK_MAX).toInt())
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                if (!viewerIsVideo) return
                seekDragging = true
                stopTicker()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekDragging = false
                if (!viewerIsVideo) return
                val mp = player ?: return
                val dur = videoDuration
                if (dur > 0) {
                    val target = (dur.toLong() * seekBar?.progress.orZero() / SEEK_MAX).toInt()
                    try {
                        mp.seekTo(target)
                        positionLabel.text = formatTime(target)
                        if (mp.isPlaying) startTicker()
                    } catch (_: Exception) {
                    }
                }
            }
        })
    }

    private fun Int?.orZero(): Int = this ?: 0

    // ---------------------------------------------------------------------------------------------
    // Öffnen / Schließen
    // ---------------------------------------------------------------------------------------------

    fun open(entry: VaultEntry) {
        if (!VaultManager.isUnlocked()) return
        close()

        val gen = ++generation
        entryRef = entry
        infoRef = null
        container.visibility = View.VISIBLE
        titleLabel.text = entry.displayName ?: entry.file.nameWithoutExtension
        metaLabel.text = ""
        errorLabel.visibility = View.GONE
        loading.visibility = View.VISIBLE
        imageView.visibility = View.GONE
        videoView.visibility = View.GONE
        playPause.visibility = View.GONE
        videoBar.visibility = View.GONE
        bottomBar.visibility = View.GONE
        hint.visibility = View.GONE
        imageView.setImageDrawable(null)

        val appContext = activity.applicationContext
        activity.lifecycleScope.launch {
            val infoResult = withContext(Dispatchers.IO) {
                runCatching { VaultManager.readEntryInfo(appContext, entry.file) }
            }
            if (gen != generation || !isOpen || activity.isFinishing || activity.isDestroyed) return@launch
            val info = infoResult.getOrNull()
            if (info == null) {
                Log.e(TAG, "Could not read vault entry info", infoResult.exceptionOrNull())
                showError(R.string.vault_preview_error)
                return@launch
            }
            infoRef = info
            titleLabel.text = info.displayName
            metaLabel.text = activity.getString(
                R.string.vault_preview_info,
                Formatter.formatShortFileSize(activity, info.sizeBytes),
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(Date(info.addedAt))
            )

            val mime = info.mimeType.lowercase(Locale.US)
            when {
                mime.startsWith("video/") -> startVideo(entry)
                mime.startsWith("image/") -> loadImage(gen, entry, info)
                else -> {
                    close()
                    onShowFileInfo(entry.file, info, R.string.vault_preview_unavailable)
                }
            }
        }
    }

    fun close() {
        generation++
        stopTicker()
        releaseVideo()
        imageView.setImageDrawable(null)
        imageBitmap?.let { if (!it.isRecycled) it.recycle() }
        imageBitmap = null
        entryRef = null
        infoRef = null
        loading.visibility = View.GONE
        errorLabel.visibility = View.GONE
        hint.visibility = View.GONE
        bottomBar.visibility = View.GONE
        imageView.visibility = View.GONE
        videoView.visibility = View.GONE
        container.visibility = View.GONE
    }

    fun handleBackPressed(): Boolean {
        if (!isOpen) return false
        close()
        return true
    }

    // ---------------------------------------------------------------------------------------------
    // Bilder
    // ---------------------------------------------------------------------------------------------

    private fun loadImage(gen: Int, entry: VaultEntry, info: VaultFileInfo) {
        if (info.sizeBytes > VaultManager.MAX_IMAGE_PREVIEW_BYTES) {
            showError(R.string.vault_preview_image_too_large)
            return
        }
        val appContext = activity.applicationContext
        activity.lifecycleScope.launch {
            val bitmapResult = withContext(Dispatchers.IO) {
                runCatching {
                    val data = VaultManager.readEntry(appContext, entry.file)
                    decodeVaultBitmap(data.bytes, 2560, 2560)
                }
            }
            if (gen != generation || !isOpen) {
                bitmapResult.getOrNull()?.let { if (!it.isRecycled) it.recycle() }
                return@launch
            }
            val decoded = bitmapResult.getOrNull()
            if (decoded == null) {
                Log.e(TAG, "Image decode failed", bitmapResult.exceptionOrNull())
                showError(R.string.vault_viewer_image_failed)
                return@launch
            }
            imageBitmap = decoded
            loading.visibility = View.GONE
            errorLabel.visibility = View.GONE
            imageView.setImageBitmap(decoded)
            imageView.visibility = View.VISIBLE
            hint.visibility = View.VISIBLE
            bottomBar.visibility = View.VISIBLE
            btnEdit.visibility =
                if (info.mimeType.startsWith("image/", ignoreCase = true)) View.VISIBLE else View.GONE
            imageView.post {
                if (gen == generation && isOpen) imageView.resetZoom()
            }
        }
    }

    private fun showError(messageRes: Int) {
        stopTicker()
        releaseVideo()
        imageView.setImageDrawable(null)
        imageBitmap?.let { if (!it.isRecycled) it.recycle() }
        imageBitmap = null
        imageView.visibility = View.GONE
        loading.visibility = View.GONE
        hint.visibility = View.GONE
        bottomBar.visibility = View.GONE
        videoBar.visibility = View.GONE
        playPause.visibility = View.GONE
        errorLabel.setText(messageRes)
        errorLabel.visibility = View.VISIBLE
    }

    // ---------------------------------------------------------------------------------------------
    // Videos (Streaming direkt aus dem verschlüsselten Container)
    // ---------------------------------------------------------------------------------------------

    private fun startVideo(entry: VaultEntry) {
        viewerIsVideo = true
        videoPrepared = false
        videoSurfaceReady = false
        videoSurfaceAttached = false
        videoPendingPlay = false
        videoDuration = 0
        seekDragging = false

        imageView.visibility = View.GONE
        errorLabel.visibility = View.GONE
        loading.visibility = View.VISIBLE
        videoView.visibility = View.VISIBLE
        videoBar.visibility = View.VISIBLE
        bottomBar.visibility = View.GONE
        hint.visibility = View.VISIBLE
        playPause.visibility = View.GONE
        seekBar.progress = 0
        positionLabel.text = formatTime(0)
        durationLabel.text = formatTime(0)

        videoView.surfaceTextureListener = textureListener
        videoView.onSingleTap = { toggleVideoPlayback() }

        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            mp.setOnPreparedListener { prepared ->
                if (prepared === player) {
                    videoPrepared = true
                    videoDuration = max(0, prepared.duration)
                    val w = prepared.videoWidth
                    val h = prepared.videoHeight
                    if (w > 0 && h > 0) videoView.setVideoSize(w, h)
                    durationLabel.text = formatTime(videoDuration)
                    attachSurfaceIfPossible()
                    maybeShowVideoReady()
                }
            }
            mp.setOnCompletionListener { completed ->
                if (completed === player) {
                    stopTicker()
                    updatePlayButton(false)
                    seekBar.progress = SEEK_MAX
                    positionLabel.text = formatTime(videoDuration)
                    videoPendingPlay = false
                }
            }
            mp.setOnErrorListener { failed, what, extra ->
                Log.e(TAG, "MediaPlayer error what=$what extra=$extra")
                if (failed === player) {
                    releaseVideo()
                    if (isOpen) showError(R.string.vault_viewer_video_failed)
                }
                true
            }
            val source = VaultManager.openEntryDataSource(activity.applicationContext, entry.file)
            dataSource = source
            mp.setDataSource(source)
            mp.prepareAsync()
            attachSurfaceIfPossible()
            maybeShowVideoReady()
        } catch (e: Exception) {
            Log.e(TAG, "Video preparation failed", e)
            releaseVideo()
            if (isOpen) showError(R.string.vault_viewer_video_failed)
        }
    }

    private fun attachSurfaceIfPossible() {
        if (videoSurfaceAttached) return
        val mp = player ?: return
        val surface = videoSurface ?: return
        try {
            mp.setSurface(surface)
            videoSurfaceAttached = true
        } catch (e: Exception) {
            Log.e(TAG, "Setting video surface failed", e)
        }
    }

    private fun maybeShowVideoReady() {
        if (!viewerIsVideo) return
        val mp = player ?: return
        if (!videoPrepared || !videoSurfaceReady) return
        loading.visibility = View.GONE
        errorLabel.visibility = View.GONE
        videoView.visibility = View.VISIBLE
        videoBar.visibility = View.VISIBLE
        hint.visibility = View.VISIBLE
        durationLabel.text = formatTime(videoDuration)
        if (videoPendingPlay) {
            videoPendingPlay = false
            startVideoPlayback()
        } else {
            updatePlayButton(mp.isPlaying)
        }
    }

    private fun updatePlayButton(playing: Boolean) {
        if (!viewerIsVideo) {
            playPause.visibility = View.GONE
            return
        }
        playPause.setImageResource(R.drawable.ic_play)
        playPause.contentDescription = activity.getString(
            if (playing) R.string.vault_viewer_pause else R.string.vault_viewer_play
        )
        playPause.visibility = if (playing) View.GONE else View.VISIBLE
    }

    private fun startVideoPlayback() {
        val mp = player ?: return
        if (!videoPrepared || !videoSurfaceReady) {
            videoPendingPlay = true
            return
        }
        try {
            if (videoDuration > 0 && mp.currentPosition >= videoDuration - 80) {
                mp.seekTo(0)
            }
            attachSurfaceIfPossible()
            mp.start()
            updatePlayButton(true)
            startTicker()
        } catch (e: Exception) {
            Log.e(TAG, "Video start failed", e)
            showError(R.string.vault_viewer_video_failed)
        }
    }

    private fun toggleVideoPlayback() {
        if (!viewerIsVideo) return
        val mp = player ?: return
        if (!videoPrepared) return
        try {
            if (mp.isPlaying) {
                mp.pause()
                updatePlayButton(false)
                stopTicker()
            } else {
                startVideoPlayback()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Video toggle failed", e)
            showError(R.string.vault_viewer_video_failed)
        }
    }

    private fun startTicker() {
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    private fun stopTicker() {
        handler.removeCallbacks(ticker)
    }

    private fun releaseVideo() {
        stopTicker()
        viewerIsVideo = false
        videoPrepared = false
        videoSurfaceReady = false
        videoSurfaceAttached = false
        videoPendingPlay = false
        seekDragging = false
        videoDuration = 0

        videoView.onSingleTap = null
        videoView.surfaceTextureListener = null
        val mp = player
        player = null
        try {
            mp?.setSurface(null)
        } catch (_: Exception) {
        }
        try {
            mp?.reset()
        } catch (_: Exception) {
        }
        try {
            mp?.release()
        } catch (_: Exception) {
        }
        try {
            dataSource?.close()
        } catch (_: Exception) {
        }
        dataSource = null
        try {
            videoSurface?.release()
        } catch (_: Exception) {
        }
        videoSurface = null
        videoView.visibility = View.GONE
        videoBar.visibility = View.GONE
        playPause.visibility = View.GONE
        seekBar.progress = 0
        positionLabel.text = formatTime(0)
        durationLabel.text = formatTime(0)
    }

    private fun formatTime(ms: Int): String {
        val totalSeconds = (ms.coerceAtLeast(0) / 1000)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Löschen
    // ---------------------------------------------------------------------------------------------

    private fun confirmDelete() {
        val entry = entryRef ?: return
        val gen = generation
        AlertDialog.Builder(activity)
            .setTitle(R.string.vault_delete_title)
            .setMessage(R.string.vault_viewer_delete_in_viewer)
            .setPositiveButton(R.string.vault_delete) { _, _ ->
                val appContext = activity.applicationContext
                activity.lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        VaultManager.deleteEntry(appContext, entry.file)
                    }
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    if (!VaultManager.isUnlocked()) return@launch
                    if (ok) {
                        if (gen == generation) close()
                        Toast.makeText(activity, R.string.vault_deleted_toast, Toast.LENGTH_SHORT).show()
                        onEntriesChanged()
                    } else {
                        Toast.makeText(activity, R.string.vault_delete_error, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

/**
 * Gemeinsame Fassade für Vollbild-Viewer und Fotoeditor innerhalb der VaultActivity.
 */
class VaultMediaOverlay(
    activity: AppCompatActivity,
    onEntriesChanged: () -> Unit,
    onShowFileInfo: (File, VaultFileInfo, Int?) -> Unit
) {
    private val editor = PhotoEditorOverlay(activity, onEntriesChanged)
    private val viewer = VaultViewerOverlay(activity, { entry -> editor.open(entry) }, onEntriesChanged, onShowFileInfo)

    fun openViewer(entry: VaultEntry) = viewer.open(entry)

    fun closeAll() {
        viewer.close()
        editor.close()
    }

    fun handleBackPressed(): Boolean {
        if (editor.handleBackPressed()) return true
        return viewer.handleBackPressed()
    }
}

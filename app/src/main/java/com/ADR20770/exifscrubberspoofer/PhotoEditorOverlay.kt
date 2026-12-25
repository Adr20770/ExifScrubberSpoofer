package com.ADR20770.exifscrubberspoofer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.drawable.GradientDrawable
import android.util.Log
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
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Fotoeditor als Overlay innerhalb der VaultActivity. Arbeitet ausschließlich auf einem bereits
 * entschlüsselten Bitmap im RAM; beim Speichern wird das Ergebnis neu verschlüsselt (EXV2) in den
 * Tresor importiert. Es entstehen keine Klartext-Temporärdateien.
 */
class PhotoEditorOverlay(
    private val activity: AppCompatActivity,
    private val onEntriesChanged: () -> Unit
) {

    private enum class Tool { VIEW, CROP, ROTATE, ADJUST, FILTER, DRAW }
    private enum class Filter { ORIGINAL, BW, SEPIA, WARM, COOL, VIVID, MATTE }

    companion object {
        private const val TAG = "PhotoEditorOverlay"
        private const val THIN_BRUSH = 0.006f
        private const val MEDIUM_BRUSH = 0.012f
        private const val THICK_BRUSH = 0.024f
        private val COLOR_WHITE = Color.WHITE
        private val COLOR_BLACK = Color.BLACK
        private val COLOR_RED = 0xFFE53935.toInt()
        private val COLOR_BLUE = 0xFF1E88E5.toInt()
        private val COLOR_GREEN = 0xFF43A047.toInt()
        private val COLOR_YELLOW = 0xFFFDD835.toInt()
        private val COLOR_ORANGE = 0xFFFB8C00.toInt()
    }

    private val container: View = activity.findViewById(R.id.vaultEditorContainer)
    private val btnClose: ImageButton = activity.findViewById(R.id.editorClose)
    private val subtitle: TextView = activity.findViewById(R.id.editorSubtitle)
    private val btnSave: MaterialButton = activity.findViewById(R.id.editorSave)
    private val editorView: PhotoEditorView = activity.findViewById(R.id.editorView)
    private val loading: ProgressBar = activity.findViewById(R.id.editorLoading)
    private val errorLabel: TextView = activity.findViewById(R.id.editorError)
    private val hint: TextView = activity.findViewById(R.id.editorHint)

    private val toolGroup: ChipGroup = activity.findViewById(R.id.editorToolGroup)
    private val toolView: Chip = activity.findViewById(R.id.editorToolView)
    private val toolCrop: Chip = activity.findViewById(R.id.editorToolCrop)
    private val toolRotate: Chip = activity.findViewById(R.id.editorToolRotate)
    private val toolAdjust: Chip = activity.findViewById(R.id.editorToolAdjust)
    private val toolFilter: Chip = activity.findViewById(R.id.editorToolFilter)
    private val toolDraw: Chip = activity.findViewById(R.id.editorToolDraw)

    private val cropPanel: View = activity.findViewById(R.id.editorCropPanel)
    private val rotatePanel: View = activity.findViewById(R.id.editorRotatePanel)
    private val adjustPanel: View = activity.findViewById(R.id.editorAdjustPanel)
    private val filterPanel: View = activity.findViewById(R.id.editorFilterPanel)
    private val drawPanel: View = activity.findViewById(R.id.editorDrawPanel)

    private val cropAspectGroup: ChipGroup = activity.findViewById(R.id.editorCropAspectGroup)
    private val cropAspectFree: Chip = activity.findViewById(R.id.cropAspectFree)
    private val cropAspect1x1: Chip = activity.findViewById(R.id.cropAspect1x1)
    private val cropAspect4x3: Chip = activity.findViewById(R.id.cropAspect4x3)
    private val cropAspect16x9: Chip = activity.findViewById(R.id.cropAspect16x9)
    private val cropAspect3x4: Chip = activity.findViewById(R.id.cropAspect3x4)
    private val cropApply: MaterialButton = activity.findViewById(R.id.editorCropApply)
    private val cropCancel: MaterialButton = activity.findViewById(R.id.editorCropCancel)

    private val rotateLeft: MaterialButton = activity.findViewById(R.id.editorRotateLeft)
    private val rotateRight: MaterialButton = activity.findViewById(R.id.editorRotateRight)
    private val flipH: MaterialButton = activity.findViewById(R.id.editorFlipH)
    private val flipV: MaterialButton = activity.findViewById(R.id.editorFlipV)

    private val brightnessBar: SeekBar = activity.findViewById(R.id.editorBrightness)
    private val contrastBar: SeekBar = activity.findViewById(R.id.editorContrast)
    private val saturationBar: SeekBar = activity.findViewById(R.id.editorSaturation)
    private val brightnessValue: TextView = activity.findViewById(R.id.editorBrightnessValue)
    private val contrastValue: TextView = activity.findViewById(R.id.editorContrastValue)
    private val saturationValue: TextView = activity.findViewById(R.id.editorSaturationValue)
    private val adjustReset: MaterialButton = activity.findViewById(R.id.editorAdjustReset)

    private val filterGroup: ChipGroup = activity.findViewById(R.id.editorFilterGroup)
    private val brushGroup: ChipGroup = activity.findViewById(R.id.editorBrushSizeGroup)
    private val drawUndo: MaterialButton = activity.findViewById(R.id.editorDrawUndo)
    private val drawClear: MaterialButton = activity.findViewById(R.id.editorDrawClear)

    private val colorSwatches: List<Pair<View, Int>> = listOf(
        activity.findViewById<View>(R.id.editorColorWhite) to COLOR_WHITE,
        activity.findViewById<View>(R.id.editorColorBlack) to COLOR_BLACK,
        activity.findViewById<View>(R.id.editorColorRed) to COLOR_RED,
        activity.findViewById<View>(R.id.editorColorBlue) to COLOR_BLUE,
        activity.findViewById<View>(R.id.editorColorGreen) to COLOR_GREEN,
        activity.findViewById<View>(R.id.editorColorYellow) to COLOR_YELLOW,
        activity.findViewById<View>(R.id.editorColorOrange) to COLOR_ORANGE
    )

    private val strokes = mutableListOf<EditorStroke>()
    private var generation = 0
    private var active = false
    private var busy = false
    private var suppress = false
    private var currentTool = Tool.VIEW
    private var entry: VaultEntry? = null
    private var info: VaultFileInfo? = null
    private var bitmap: Bitmap? = null

    private var filter = Filter.ORIGINAL
    private var brightnessDelta = 0
    private var contrastProgress = 100
    private var saturationProgress = 100
    private var brushColor = COLOR_RED
    private var brushWidth = MEDIUM_BRUSH

    val isOpen: Boolean get() = container.visibility == View.VISIBLE

    init {
        bindUi()
        applySwatchSelection()
        updateDrawActionButtons()
        resetControlsForOpen()
        suppress = false
        selectTool(Tool.VIEW)
    }

    private fun bindUi() {
        btnClose.setOnClickListener { if (!busy) close() }
        btnSave.setOnClickListener { if (canEdit()) showSaveDialog() }

        editorView.onStrokeFinished = { stroke ->
            if (active && !busy) {
                strokes.add(stroke)
                updateDrawActionButtons()
                editorView.notifyStrokesChanged()
            }
        }

        toolGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppress) return@setOnCheckedStateChangeListener
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val tool = when (id) {
                R.id.editorToolView -> Tool.VIEW
                R.id.editorToolCrop -> Tool.CROP
                R.id.editorToolRotate -> Tool.ROTATE
                R.id.editorToolAdjust -> Tool.ADJUST
                R.id.editorToolFilter -> Tool.FILTER
                R.id.editorToolDraw -> Tool.DRAW
                else -> return@setOnCheckedStateChangeListener
            }
            selectTool(tool)
        }

        cropAspectGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppress) return@setOnCheckedStateChangeListener
            if (currentTool != Tool.CROP) return@setOnCheckedStateChangeListener
            editorView.applyCropAspect(aspectForChip(checkedIds.firstOrNull()))
        }

        cropApply.setOnClickListener {
            if (canEdit() && currentTool == Tool.CROP) applyCrop()
        }
        cropCancel.setOnClickListener {
            if (canEdit() && currentTool == Tool.CROP) {
                editorView.resetCropFull()
                switchTool(Tool.VIEW)
            }
        }

        rotateLeft.setOnClickListener { if (canEdit()) rotateBitmap(clockwise = false) }
        rotateRight.setOnClickListener { if (canEdit()) rotateBitmap(clockwise = true) }
        flipH.setOnClickListener { if (canEdit()) flipBitmap(horizontal = true) }
        flipV.setOnClickListener { if (canEdit()) flipBitmap(horizontal = false) }

        val adjustListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (suppress) return
                when (seekBar?.id) {
                    R.id.editorBrightness -> brightnessDelta = progress - 100
                    R.id.editorContrast -> contrastProgress = progress
                    R.id.editorSaturation -> saturationProgress = progress
                }
                updateAdjustLabels()
                updateColorPreview()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        brightnessBar.setOnSeekBarChangeListener(adjustListener)
        contrastBar.setOnSeekBarChangeListener(adjustListener)
        saturationBar.setOnSeekBarChangeListener(adjustListener)

        adjustReset.setOnClickListener {
            if (!canEdit()) return@setOnClickListener
            suppress = true
            brightnessBar.progress = 100
            contrastBar.progress = 100
            saturationBar.progress = 100
            suppress = false
            brightnessDelta = 0
            contrastProgress = 100
            saturationProgress = 100
            updateAdjustLabels()
            updateColorPreview()
        }

        filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppress) return@setOnCheckedStateChangeListener
            filter = when (checkedIds.firstOrNull()) {
                R.id.editorFilterBw -> Filter.BW
                R.id.editorFilterSepia -> Filter.SEPIA
                R.id.editorFilterWarm -> Filter.WARM
                R.id.editorFilterCool -> Filter.COOL
                R.id.editorFilterVivid -> Filter.VIVID
                R.id.editorFilterMatte -> Filter.MATTE
                else -> Filter.ORIGINAL
            }
            updateColorPreview()
        }

        colorSwatches.forEach { (view, color) ->
            view.setOnClickListener {
                if (!canEdit()) return@setOnClickListener
                brushColor = color
                editorView.brushColor = color
                applySwatchSelection()
            }
        }

        brushGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppress) return@setOnCheckedStateChangeListener
            brushWidth = when (checkedIds.firstOrNull()) {
                R.id.editorBrushThin -> THIN_BRUSH
                R.id.editorBrushThick -> THICK_BRUSH
                else -> MEDIUM_BRUSH
            }
            editorView.brushWidthFraction = brushWidth
        }

        drawUndo.setOnClickListener {
            if (!canEdit()) return@setOnClickListener
            if (strokes.removeLastOrNull() != null) {
                editorView.notifyStrokesChanged()
                updateDrawActionButtons()
            }
        }
        drawClear.setOnClickListener {
            if (!canEdit()) return@setOnClickListener
            if (strokes.isNotEmpty()) {
                strokes.clear()
                editorView.notifyStrokesChanged()
                updateDrawActionButtons()
            }
        }
    }

    private fun canEdit(): Boolean =
        active && !busy && bitmap != null && !activity.isFinishing && !activity.isDestroyed

    private fun resetControlsForOpen() {
        val wasSuppressed = suppress
        suppress = true
        filter = Filter.ORIGINAL
        brightnessDelta = 0
        contrastProgress = 100
        saturationProgress = 100
        filterGroup.check(R.id.editorFilterOriginal)
        brightnessBar.progress = 100
        contrastBar.progress = 100
        saturationBar.progress = 100
        brightnessValue.text = "0"
        contrastValue.text = "0"
        saturationValue.text = "0"
        brushColor = COLOR_RED
        brushWidth = MEDIUM_BRUSH
        brushGroup.check(R.id.editorBrushMedium)
        cropAspectGroup.check(R.id.cropAspectFree)
        toolGroup.check(R.id.editorToolView)
        editorView.brushColor = brushColor
        editorView.brushWidthFraction = brushWidth
        strokes.clear()
        editorView.setStrokes(strokes)
        editorView.resetCropFull()
        editorView.setPreviewFilter(null)
        applySwatchSelection()
        updateDrawActionButtons()
        suppress = wasSuppressed
        selectTool(Tool.VIEW)
    }

    private fun updateAdjustLabels() {
        brightnessValue.text = signed(brightnessDelta)
        contrastValue.text = signed(contrastProgress - 100)
        saturationValue.text = signed(saturationProgress - 100)
    }

    private fun signed(value: Int): String = if (value > 0) "+$value" else value.toString()

    private fun updateDrawActionButtons() {
        drawUndo.isEnabled = canEdit() && strokes.isNotEmpty()
        drawClear.isEnabled = canEdit() && strokes.isNotEmpty()
    }

    private fun applySwatchSelection() {
        for ((view, color) in colorSwatches) {
            val selected = color == brushColor
            val drawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                setStroke(
                    if (selected) dp(3) else dp(1),
                    if (selected) 0xFF669DF6.toInt() else 0x66FFFFFF
                )
            }
            view.background = drawable
        }
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    private fun aspectForChip(chipId: Int?): Float? = when (chipId) {
        R.id.cropAspect1x1 -> 1f
        R.id.cropAspect4x3 -> 4f / 3f
        R.id.cropAspect16x9 -> 16f / 9f
        R.id.cropAspect3x4 -> 3f / 4f
        else -> null
    }

    private fun checkToolChipSilently(tool: Tool) {
        val wasSuppressed = suppress
        suppress = true
        val chip = when (tool) {
            Tool.VIEW -> toolView
            Tool.CROP -> toolCrop
            Tool.ROTATE -> toolRotate
            Tool.ADJUST -> toolAdjust
            Tool.FILTER -> toolFilter
            Tool.DRAW -> toolDraw
        }
        toolGroup.check(chip.id)
        suppress = wasSuppressed
    }

    private fun checkCropFreeSilently() {
        val wasSuppressed = suppress
        suppress = true
        cropAspectGroup.check(R.id.cropAspectFree)
        suppress = wasSuppressed
    }

    /** Wählt ein Werkzeug samt Panel und passendem Touch-Modus der Vorschau. */
    private fun selectTool(tool: Tool) {
        currentTool = tool
        val wasCrop = editorView.getMode() == PhotoEditorView.Mode.CROP
        if (wasCrop && tool != Tool.CROP) {
            editorView.resetCropFull()
            editorView.setMode(PhotoEditorView.Mode.VIEW)
            checkCropFreeSilently()
        }

        when (tool) {
            Tool.CROP -> {
                if (editorView.getMode() != PhotoEditorView.Mode.CROP) {
                    editorView.resetCropFull()
                    editorView.setMode(PhotoEditorView.Mode.CROP)
                }
                editorView.applyCropAspect(aspectForChip(cropAspectGroup.checkedChipId))
            }
            Tool.DRAW -> editorView.setMode(PhotoEditorView.Mode.DRAW)
            else -> editorView.setMode(PhotoEditorView.Mode.VIEW)
        }

        cropPanel.visibility = if (tool == Tool.CROP) View.VISIBLE else View.GONE
        rotatePanel.visibility = if (tool == Tool.ROTATE) View.VISIBLE else View.GONE
        adjustPanel.visibility = if (tool == Tool.ADJUST) View.VISIBLE else View.GONE
        filterPanel.visibility = if (tool == Tool.FILTER) View.VISIBLE else View.GONE
        drawPanel.visibility = if (tool == Tool.DRAW) View.VISIBLE else View.GONE
        hint.visibility = when (tool) {
            Tool.VIEW, Tool.ROTATE, Tool.ADJUST, Tool.FILTER -> View.VISIBLE
            Tool.CROP, Tool.DRAW -> View.GONE
        }
    }

    private fun switchTool(tool: Tool) {
        checkToolChipSilently(tool)
        selectTool(tool)
    }

    // ---------------------------------------------------------------------------------------------
    // Öffnen / Schließen / Laden
    // ---------------------------------------------------------------------------------------------

    fun open(editorEntry: VaultEntry) {
        if (!VaultManager.isUnlocked()) return
        close()

        val gen = ++generation
        active = true
        busy = false
        entry = editorEntry
        info = null
        container.visibility = View.VISIBLE
        errorLabel.visibility = View.GONE
        errorLabel.setText(R.string.editor_load_failed)
        loading.visibility = View.VISIBLE
        btnClose.isEnabled = true
        btnSave.isEnabled = false
        toolGroup.isEnabled = false
        editorView.isEnabled = true
        subtitle.text = editorEntry.displayName ?: editorEntry.file.nameWithoutExtension
        resetControlsForOpen()
        updateDrawActionButtons()

        val appContext = activity.applicationContext
        activity.lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val loadedInfo = VaultManager.readEntryInfo(appContext, editorEntry.file)
                    if (!loadedInfo.mimeType.startsWith("image/", ignoreCase = true)) {
                        throw IOException("Entry is not an image")
                    }
                    if (loadedInfo.sizeBytes > VaultManager.MAX_IMAGE_PREVIEW_BYTES) {
                        throw IOException("Image too large for editor")
                    }
                    val data = VaultManager.readEntry(appContext, editorEntry.file)
                    val decoded = decodeVaultBitmap(data.bytes, 2560, 2560)
                        ?: throw IOException("Image decode failed")
                    loadedInfo to decoded
                }
            }
            if (gen != generation || !active) {
                loaded.getOrNull()?.second?.let { if (!it.isRecycled) it.recycle() }
                return@launch
            }
            val result = loaded.getOrNull()
            if (result == null) {
                Log.e(TAG, "Editor load failed", loaded.exceptionOrNull())
                loading.visibility = View.GONE
                errorLabel.visibility = View.VISIBLE
                return@launch
            }
            info = result.first
            bitmap = result.second
            loading.visibility = View.GONE
            errorLabel.visibility = View.GONE
            editorView.setBitmap(result.second)
            editorView.setStrokes(strokes)
            editorView.brushColor = brushColor
            editorView.brushWidthFraction = brushWidth
            switchTool(Tool.VIEW)
            updateEditorDimensions()
            updateAdjustLabels()
            updateColorPreview()
            toolGroup.isEnabled = true
            btnSave.isEnabled = true
            updateDrawActionButtons()
        }
    }

    fun close() {
        generation++
        val hadBitmap = bitmap
        active = false
        busy = false
        entry = null
        info = null
        bitmap = null
        editorView.isEnabled = true
        editorView.setBitmap(null)
        editorView.setPreviewFilter(null)
        strokes.clear()
        editorView.setStrokes(strokes)
        if (hadBitmap != null && !hadBitmap.isRecycled) hadBitmap.recycle()
        loading.visibility = View.GONE
        errorLabel.visibility = View.GONE
        btnSave.isEnabled = false
        btnClose.isEnabled = true
        toolGroup.isEnabled = false
        container.visibility = View.GONE
    }

    fun handleBackPressed(): Boolean {
        if (!isOpen) return false
        if (!busy) close()
        return true
    }

    private fun updateEditorDimensions() {
        val bmp = bitmap ?: return
        val name = info?.displayName ?: entry?.displayName ?: ""
        subtitle.text = if (name.isBlank()) {
            "${bmp.width}×${bmp.height} px"
        } else {
            "$name · ${bmp.width}×${bmp.height} px"
        }
    }

    private fun updateBusyUi(isBusy: Boolean) {
        busy = isBusy
        btnSave.isEnabled = !isBusy && bitmap != null && active
        btnClose.isEnabled = !isBusy
        toolGroup.isEnabled = !isBusy && bitmap != null
        editorView.isEnabled = !isBusy
        if (active) loading.visibility = if (isBusy) View.VISIBLE else View.GONE
        updateDrawActionButtons()
    }

    // ---------------------------------------------------------------------------------------------
    // Bildoperationen
    // ---------------------------------------------------------------------------------------------

    private fun applyCrop() {
        val src = bitmap ?: return
        val r = editorView.getCropRect()
        if (r.width() <= 0.0001f || r.height() <= 0.0001f) {
            switchTool(Tool.VIEW)
            return
        }
        val full = r.left <= 0.0005f && r.top <= 0.0005f &&
            r.right >= 0.9995f && r.bottom >= 0.9995f
        if (full) {
            editorView.resetCropFull()
            switchTool(Tool.VIEW)
            return
        }
        val left = (r.left * src.width).roundToInt().coerceIn(0, src.width - 1)
        val top = (r.top * src.height).roundToInt().coerceIn(0, src.height - 1)
        val right = (r.right * src.width).roundToInt().coerceIn(left + 1, src.width)
        val bottom = (r.bottom * src.height).roundToInt().coerceIn(top + 1, src.height)
        val cropped = Bitmap.createBitmap(src, left, top, right - left, bottom - top)
        transformStrokesForCrop(r.left, r.top, r.width(), r.height())
        replaceWorkingBitmap(cropped)
        editorView.resetCropFull()
        checkCropFreeSilently()
        switchTool(Tool.VIEW)
    }

    private fun transformStrokesForCrop(left: Float, top: Float, width: Float, height: Float) {
        if (width <= 0f || height <= 0f) return
        for (stroke in strokes) {
            for (point in stroke.points) {
                point.x = ((point.x - left) / width).coerceIn(0f, 1f)
                point.y = ((point.y - top) / height).coerceIn(0f, 1f)
            }
        }
    }

    private fun rotateBitmap(clockwise: Boolean) {
        val src = bitmap ?: return
        val matrix = Matrix().apply { postRotate(if (clockwise) 90f else -90f) }
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        for (stroke in strokes) {
            for (point in stroke.points) {
                val ox = point.x
                val oy = point.y
                if (clockwise) {
                    point.x = 1f - oy
                    point.y = ox
                } else {
                    point.x = oy
                    point.y = 1f - ox
                }
            }
        }
        replaceWorkingBitmap(rotated)
    }

    private fun flipBitmap(horizontal: Boolean) {
        val src = bitmap ?: return
        val matrix = Matrix().apply {
            if (horizontal) postScale(-1f, 1f) else postScale(1f, -1f)
        }
        val flipped = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        for (stroke in strokes) {
            for (point in stroke.points) {
                if (horizontal) point.x = 1f - point.x else point.y = 1f - point.y
            }
        }
        replaceWorkingBitmap(flipped)
    }

    private fun replaceWorkingBitmap(newBitmap: Bitmap) {
        val old = bitmap
        bitmap = newBitmap
        editorView.setBitmap(newBitmap)
        editorView.setStrokes(strokes)
        editorView.notifyStrokesChanged()
        if (old != null && old !== newBitmap && !old.isRecycled) old.recycle()
        updateEditorDimensions()
    }

    // ---------------------------------------------------------------------------------------------
    // Farbe / Filter (Vorschau und finale Anwendung teilen dieselbe Farbmatrix)
    // ---------------------------------------------------------------------------------------------

    private fun updateColorPreview() {
        val matrix = buildColorMatrix(filter, brightnessDelta, contrastProgress, saturationProgress)
        editorView.setPreviewFilter(ColorMatrixColorFilter(matrix))
    }

    private fun buildColorMatrix(
        filter: Filter,
        brightnessDelta: Int,
        contrastProgress: Int,
        saturationProgress: Int
    ): ColorMatrix {
        val m = ColorMatrix()
        when (filter) {
            Filter.ORIGINAL -> Unit
            Filter.BW -> m.setSaturation(0f)
            Filter.SEPIA -> m.set(
                floatArrayOf(
                    0.393f, 0.769f, 0.189f, 0f, 0f,
                    0.349f, 0.686f, 0.168f, 0f, 0f,
                    0.272f, 0.534f, 0.131f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            Filter.WARM -> m.set(
                floatArrayOf(
                    1.08f, 0.02f, 0f, 0f, 4f,
                    0.01f, 1.03f, 0f, 0f, 0f,
                    0f, 0f, 0.90f, 0f, -4f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            Filter.COOL -> m.set(
                floatArrayOf(
                    0.92f, 0f, 0f, 0f, -3f,
                    0f, 1.0f, 0.02f, 0f, 0f,
                    0f, 0.02f, 1.10f, 0f, 5f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            Filter.VIVID -> m.setSaturation(1.5f)
            Filter.MATTE -> {
                m.setSaturation(0.82f)
                m.postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            0.88f, 0f, 0f, 0f, 24f,
                            0f, 0.88f, 0f, 0f, 24f,
                            0f, 0f, 0.88f, 0f, 24f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
        }

        val saturationMatrix = ColorMatrix().apply {
            setSaturation(saturationProgress / 100f)
        }
        m.postConcat(saturationMatrix)

        val contrast = contrastProgress / 100f
        val translation = 128f * (1f - contrast)
        val contrastMatrix = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, translation,
                0f, contrast, 0f, 0f, translation,
                0f, 0f, contrast, 0f, translation,
                0f, 0f, 0f, 1f, 0f
            )
        )
        m.postConcat(contrastMatrix)

        val brightness = brightnessDelta * 1.2f
        val brightnessMatrix = ColorMatrix(
            floatArrayOf(
                1f, 0f, 0f, 0f, brightness,
                0f, 1f, 0f, 0f, brightness,
                0f, 0f, 1f, 0f, brightness,
                0f, 0f, 0f, 1f, 0f
            )
        )
        m.postConcat(brightnessMatrix)
        return m
    }

    // ---------------------------------------------------------------------------------------------
    // Speichern
    // ---------------------------------------------------------------------------------------------

    private fun showSaveDialog() {
        if (!canEdit()) return
        AlertDialog.Builder(activity)
            .setTitle(R.string.editor_save_title)
            .setMessage(R.string.editor_save_msg)
            .setPositiveButton(R.string.editor_save_copy) { _, _ -> saveEdited(replace = false) }
            .setNeutralButton(R.string.editor_save_replace) { _, _ -> saveEdited(replace = true) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun saveEdited(replace: Boolean) {
        if (!canEdit()) return
        val base = bitmap ?: return
        val currentInfo = info ?: return
        val currentEntry = entry ?: return

        val baseSnapshot = try {
            base.copy(Bitmap.Config.ARGB_8888, false)
        } catch (e: Exception) {
            Log.e(TAG, "Bitmap copy failed", e)
            null
        }
        if (baseSnapshot == null) {
            Toast.makeText(activity, R.string.editor_save_failed, Toast.LENGTH_LONG).show()
            return
        }

        val gen = generation
        val display = currentInfo.displayName
        val isPng = currentInfo.mimeType.equals("image/png", ignoreCase = true) ||
            display.substringAfterLast('.', "").equals("png", ignoreCase = true)
        val outMime = if (isPng) "image/png" else "image/jpeg"
        val ext = if (isPng) "png" else "jpg"
        val baseName = display.substringBeforeLast('.', display).ifBlank { "image" }
        val copyName = baseName + activity.getString(R.string.editor_copy_suffix) + "." + ext
        val originalExt = display.substringAfterLast('.', "").lowercase(Locale.US)
        val sameExt = if (isPng) {
            originalExt == "png"
        } else {
            originalExt == "jpg" || originalExt == "jpeg"
        }
        val replaceName = if (sameExt && display.contains('.')) display else "$baseName.$ext"
        val targetName = if (replace) replaceName else copyName

        val snapshotStrokes = strokes.map { item ->
            EditorStroke(
                item.points.map { p -> PointF(p.x, p.y) }.toMutableList(),
                item.color,
                item.widthFraction
            )
        }
        val matrix = buildColorMatrix(filter, brightnessDelta, contrastProgress, saturationProgress)
        val opaque = !isPng
        val oldFile = currentEntry.file
        val appContext = activity.applicationContext

        updateBusyUi(true)
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    try {
                        val outBitmap = renderEditedBitmap(baseSnapshot, snapshotStrokes, matrix, opaque)
                        val bytes = try {
                            val baos = ByteArrayOutputStream()
                            val format = if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                            val quality = if (isPng) 100 else 95
                            if (!outBitmap.compress(format, quality, baos)) {
                                throw IOException("Image encoding failed")
                            }
                            baos.toByteArray()
                        } finally {
                            if (!outBitmap.isRecycled) outBitmap.recycle()
                        }
                        val imported = VaultManager.importBytes(appContext, bytes, targetName, outMime)
                        if (replace) {
                            if (!VaultManager.deleteEntry(appContext, oldFile)) {
                                // Rollback: neu importierte Datei wieder entfernen, Original bleibt.
                                VaultManager.deleteEntry(appContext, imported.file)
                                throw IOException("Could not remove original")
                            }
                        }
                        imported
                    } finally {
                        if (!baseSnapshot.isRecycled) baseSnapshot.recycle()
                    }
                }
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (gen != generation || !active) return@launch

            result.fold(
                onSuccess = {
                    busy = false
                    close()
                    Toast.makeText(
                        activity,
                        if (replace) R.string.editor_saved_replaced else R.string.editor_saved_copy,
                        Toast.LENGTH_LONG
                    ).show()
                    if (VaultManager.isUnlocked()) onEntriesChanged()
                },
                onFailure = { error ->
                    Log.e(TAG, "Saving edited image failed", error)
                    if (active) {
                        updateBusyUi(false)
                        Toast.makeText(activity, R.string.editor_save_failed, Toast.LENGTH_LONG).show()
                    }
                }
            )
        }
    }

    private fun renderEditedBitmap(
        base: Bitmap,
        strokes: List<EditorStroke>,
        matrix: ColorMatrix,
        opaqueBackground: Boolean
    ): Bitmap {
        val width = base.width
        val height = base.height
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        if (opaqueBackground) canvas.drawColor(Color.WHITE)

        val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        imagePaint.colorFilter = ColorMatrixColorFilter(matrix)
        canvas.drawBitmap(base, 0f, 0f, imagePaint)

        val minDimension = min(width, height).toFloat()
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            strokePaint.color = stroke.color
            strokePaint.strokeWidth = max(1.5f, stroke.widthFraction * minDimension)
            if (stroke.points.size == 1) {
                val p = stroke.points[0]
                val dotPaint = Paint(strokePaint).apply { style = Paint.Style.FILL }
                canvas.drawCircle(p.x * width, p.y * height, strokePaint.strokeWidth / 2f, dotPaint)
            } else {
                val path = Path()
                for (i in stroke.points.indices) {
                    val p = stroke.points[i]
                    if (i == 0) path.moveTo(p.x * width, p.y * height)
                    else path.lineTo(p.x * width, p.y * height)
                }
                canvas.drawPath(path, strokePaint)
            }
        }
        return output
    }
}

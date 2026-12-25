package com.ADR20770.exifscrubberspoofer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.exifinterface.media.ExifInterface
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Random

class SingleScrubFragment : Fragment() {

    private lateinit var statusText: TextView
    private lateinit var btnSelectImage: MaterialButton
    private lateinit var btnScrubData: MaterialButton
    private lateinit var btnShareImage: MaterialButton
    private lateinit var btnSaveToVault: MaterialButton
    private lateinit var imagePreview: ImageView
    private lateinit var previewPlaceholder: View
    private lateinit var progressBar: ProgressBar
    private lateinit var chipCleanedBadge: Chip
    private lateinit var heroCard: View
    private lateinit var emptyStateHint: View
    private lateinit var optionsSection: View
    private lateinit var bottomActionBar: View
    private lateinit var singleScrollView: ScrollView

    private lateinit var metadataCard: View
    private lateinit var metadataText: TextView
    private lateinit var checkGps: CheckBox
    private lateinit var checkCamera: CheckBox
    private lateinit var checkDate: CheckBox
    private lateinit var checkCompress: CheckBox
    private lateinit var checkDeleteOriginal: CheckBox
    private lateinit var checkShareAndBurn: CheckBox
    private lateinit var checkPixelate: CheckBox
    private lateinit var editSpoofMake: EditText
    private lateinit var editSpoofModel: EditText
    private lateinit var editSpoofDate: EditText
    private lateinit var editSpoofLat: EditText
    private lateinit var editSpoofLon: EditText
    private lateinit var spinnerCustomPresets: Spinner

    private var imageUri: Uri? = null
    private var cleanedImageUri: Uri? = null
    private var currentExifData: Map<String, String>? = null

    private lateinit var presetManager: PresetManager
    private lateinit var historyManager: HistoryManager

    private val pickMediaContract = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) {
            applySelectedUri(uri)
        } else {
            // Auswahl abgebrochen: eine bereits geladene Vorschau bleibt erhalten.
            if (imageUri == null) {
                statusText.text = getString(R.string.status_no_image)
                metadataCard.visibility = View.GONE
                renderSelectionUi()
            }
        }
    }

    private val mapPickerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val lat = data?.getDoubleExtra(MapPickerActivity.EXTRA_LAT, 0.0) ?: 0.0
            val lon = data?.getDoubleExtra(MapPickerActivity.EXTRA_LON, 0.0) ?: 0.0
            editSpoofLat.setText(lat.toString())
            editSpoofLon.setText(lon.toString())
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_single_scrub, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        presetManager = PresetManager(requireContext())
        historyManager = HistoryManager(requireContext())

        statusText = view.findViewById(R.id.statusText)
        btnSelectImage = view.findViewById(R.id.btnSelectImage)
        btnScrubData = view.findViewById(R.id.btnScrubData)
        btnShareImage = view.findViewById(R.id.btnShareImage)
        btnSaveToVault = view.findViewById(R.id.btnSaveToVault)
        imagePreview = view.findViewById(R.id.imagePreview)
        previewPlaceholder = view.findViewById(R.id.previewPlaceholder)
        progressBar = view.findViewById(R.id.progressBar)
        chipCleanedBadge = view.findViewById(R.id.chipCleanedBadge)
        heroCard = view.findViewById(R.id.heroCard)
        emptyStateHint = view.findViewById(R.id.emptyStateHint)
        optionsSection = view.findViewById(R.id.optionsSection)
        bottomActionBar = view.findViewById(R.id.bottomActionBar)
        singleScrollView = view.findViewById(R.id.singleScrollView)

        metadataCard = view.findViewById(R.id.metadataCard)
        metadataText = view.findViewById(R.id.metadataText)
        checkGps = view.findViewById(R.id.checkGps)
        checkCamera = view.findViewById(R.id.checkCamera)
        checkDate = view.findViewById(R.id.checkDate)
        checkCompress = view.findViewById(R.id.checkCompress)
        checkDeleteOriginal = view.findViewById(R.id.checkDeleteOriginal)
        checkShareAndBurn = view.findViewById(R.id.checkShareAndBurn)
        checkPixelate = view.findViewById(R.id.checkPixelate)
        editSpoofMake = view.findViewById(R.id.editSpoofMake)
        editSpoofModel = view.findViewById(R.id.editSpoofModel)
        editSpoofDate = view.findViewById(R.id.editSpoofDate)
        editSpoofLat = view.findViewById(R.id.editSpoofLat)
        editSpoofLon = view.findViewById(R.id.editSpoofLon)
        spinnerCustomPresets = view.findViewById(R.id.spinnerCustomPresets)

        loadSavedPreferences()
        setupPreferenceListeners()
        setupCustomPresetSpinner()

        btnScrubData.isEnabled = false

        view.findViewById<View>(R.id.btnExtendedExif).setOnClickListener {
            currentExifData?.let { data ->
                val htmlBuilder = StringBuilder()
                val rawTextBuilder = StringBuilder()

                if (data.isEmpty()) {
                    htmlBuilder.append("Keine EXIF-Tags gefunden")
                    rawTextBuilder.append("Keine EXIF-Tags gefunden")
                } else {
                    for ((key, value) in data) {
                        val (riskName, riskColor, emoji) = getTagRiskLevel(key)
                        htmlBuilder.append("<font color='$riskColor'><b>$emoji $key</b> [$riskName]</font><br/>")
                        htmlBuilder.append("  <font color='#888888'>$value</font><br/><br/>")
                        rawTextBuilder.append("• $key [$riskName]: $value\n")
                    }
                }

                val scrollView = android.widget.ScrollView(requireContext()).apply {
                    setPadding(32, 24, 32, 24)
                    addView(android.widget.TextView(requireContext()).apply {
                        text = androidx.core.text.HtmlCompat.fromHtml(htmlBuilder.toString(), androidx.core.text.HtmlCompat.FROM_HTML_MODE_LEGACY)
                        textSize = 13f
                    })
                }

                val gpsStr = data["GPS_LATITUDE_LONGITUDE"]
                val dialogBuilder = AlertDialog.Builder(requireContext())
                    .setTitle(R.string.btn_extended_exif)
                    .setView(scrollView)
                    .setPositiveButton(R.string.ok, null)
                    .setNeutralButton(R.string.btn_copy) { _, _ ->
                        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        val clip = android.content.ClipData.newPlainText("EXIF Data", rawTextBuilder.toString())
                        clipboard.setPrimaryClip(clip)
                        Toast.makeText(requireContext(), R.string.toast_copied, Toast.LENGTH_SHORT).show()
                    }

                if (gpsStr != null) {
                    val parts = gpsStr.split(",")
                    if (parts.size == 2) {
                        val lat = parts[0].trim().toDoubleOrNull()
                        val lon = parts[1].trim().toDoubleOrNull()
                        if (lat != null && lon != null) {
                            dialogBuilder.setNegativeButton(R.string.btn_show_on_map) { _, _ ->
                                val intent = Intent(requireContext(), MapPickerActivity::class.java).apply {
                                    putExtra(MapPickerActivity.EXTRA_LAT, lat)
                                    putExtra(MapPickerActivity.EXTRA_LON, lon)
                                }
                                startActivity(intent)
                            }
                        }
                    }
                }

                dialogBuilder.show()
            }
        }

        // Feature 1: Map Picker & Random Offset
        view.findViewById<View>(R.id.btnPickLocation).setOnClickListener {
            val intent = Intent(requireContext(), MapPickerActivity::class.java)
            mapPickerLauncher.launch(intent)
        }

        view.findViewById<View>(R.id.btnRandomOffset).setOnClickListener {
            val lat = editSpoofLat.text.toString().toDoubleOrNull() ?: 52.5200
            val lon = editSpoofLon.text.toString().toDoubleOrNull() ?: 13.4050
            // ~1000m random offset
            val random = Random()
            val latOffset = (random.nextDouble() - 0.5) * 0.02
            val lonOffset = (random.nextDouble() - 0.5) * 0.02
            editSpoofLat.setText(String.format(java.util.Locale.US, "%.4f", lat + latOffset))
            editSpoofLon.setText(String.format(java.util.Locale.US, "%.4f", lon + lonOffset))
            Toast.makeText(requireContext(), "Zufälliger GPS-Offset angewendet!", Toast.LENGTH_SHORT).show()
        }

        // Feature 2: Random Date & Shift Date
        view.findViewById<View>(R.id.btnRandomDate).setOnClickListener {
            val randomDay = Random().nextInt(365 * 25) // up to 25 years back
            val randomDate = LocalDate.now().minusDays(randomDay.toLong())
            editSpoofDate.setText(randomDate.format(DateTimeFormatter.ofPattern("yyyy:MM:dd 12:00:00")))
            Toast.makeText(requireContext(), "Zufälliges Datum generiert!", Toast.LENGTH_SHORT).show()
        }

        view.findViewById<View>(R.id.btnShiftDate).setOnClickListener {
            val builder = AlertDialog.Builder(requireContext())
            builder.setTitle("N Tage verschieben")
            val input = EditText(requireContext()).apply {
                hint = "Tage (z.B. -30 oder 15)"
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            }
            builder.setView(input)
            builder.setPositiveButton("Verschieben") { _, _ ->
                val days = input.text.toString().toIntOrNull() ?: 0
                val currentText = editSpoofDate.text.toString().trim()
                val baseDate = try {
                    LocalDate.parse(currentText.substring(0, 10), DateTimeFormatter.ofPattern("yyyy:MM:dd"))
                } catch (_: Exception) {
                    LocalDate.now()
                }
                val shifted = baseDate.plusDays(days.toLong())
                editSpoofDate.setText(shifted.format(DateTimeFormatter.ofPattern("yyyy:MM:dd")) + " 12:00:00")
                Toast.makeText(requireContext(), "Datum um $days Tage verschoben!", Toast.LENGTH_SHORT).show()
            }
            builder.setNegativeButton("Abbrechen", null)
            builder.show()
        }

        view.findViewById<View>(R.id.btnPresetLeica).setOnClickListener {
            editSpoofMake.setText("Leica")
            editSpoofModel.setText("M11")
        }
        view.findViewById<View>(R.id.btnPresetHasselblad).setOnClickListener {
            editSpoofMake.setText("Hasselblad")
            editSpoofModel.setText("X1D-50c")
        }
        view.findViewById<View>(R.id.btnPresetFilm).setOnClickListener {
            editSpoofMake.setText("Canon")
            editSpoofModel.setText("AE-1 Program")
        }
        view.findViewById<View>(R.id.btnPresetClear).setOnClickListener {
            editSpoofMake.setText("")
            editSpoofModel.setText("")
            editSpoofLat.setText("")
            editSpoofLon.setText("")
            editSpoofDate.setText("")
        }

        heroCard.setOnClickListener { pickMedia() }
        btnSelectImage.setOnClickListener { pickMedia() }

        btnScrubData.setOnClickListener {
            imageUri?.let { uri ->
                scrubAndSaveSingleImage(uri)
            }
        }

        btnShareImage.setOnClickListener {
            cleanedImageUri?.let { uri ->
                (activity as? MainActivity)?.shareImage(uri)
                if (checkShareAndBurn.isChecked) {
                    imageUri?.let { origUri ->
                        (activity as? MainActivity)?.deleteOriginalImage(origUri)
                    }
                }
            }
        }

        btnSaveToVault.setOnClickListener {
            cleanedImageUri?.let { uri ->
                // Übergibt das bereinigte Foto an den verschlüsselten Tresor. Ist der Tresor noch nicht
                // eingerichtet, führt der Tresor zuerst durch das Setup und importiert danach automatisch.
                try {
                    val ctx = requireContext()
                    val intent = Intent(ctx, VaultActivity::class.java).apply {
                        putExtra(VaultManager.EXTRA_IMPORT_URI, uri.toString())
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(intent)
                } catch (e: Exception) {
                    android.util.Log.e("SingleScrubFragment", "Could not open vault", e)
                    Toast.makeText(requireContext(), R.string.toast_vault_error, Toast.LENGTH_SHORT).show()
                }
            }
        }

        val restoredUri = savedInstanceState?.getString(KEY_IMAGE_URI)?.let { Uri.parse(it) }
        val restoredCleanedUri = savedInstanceState?.getString(KEY_CLEANED_URI)?.let { Uri.parse(it) }
        if (restoredUri != null) {
            // Konfigurationswechsel (z. B. Theme-Wechsel): Auswahl und Ergebnis erhalten.
            applySelectedUri(restoredUri)
            if (restoredCleanedUri != null) {
                cleanedImageUri = restoredCleanedUri
                statusText.text = getString(R.string.status_done)
                btnShareImage.visibility = View.VISIBLE
                btnSaveToVault.visibility = View.VISIBLE
                chipCleanedBadge.visibility = View.VISIBLE
            }
        } else if (imageUri != null) {
            applySelectedUri(imageUri!!)
        } else {
            renderSelectionUi()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_IMAGE_URI, imageUri?.toString())
        outState.putString(KEY_CLEANED_URI, cleanedImageUri?.toString())
    }

    private fun pickMedia() {
        pickMediaContract.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    }

    /** Zeigt Vorschau, Optionen und Sticky-Hauptbutton erst an, wenn ein Foto/Video geladen ist. */
    private fun renderSelectionUi() {
        val hasMedia = imageUri != null
        imagePreview.visibility = if (hasMedia) View.VISIBLE else View.GONE
        previewPlaceholder.visibility = if (hasMedia) View.GONE else View.VISIBLE
        emptyStateHint.visibility = if (hasMedia) View.GONE else View.VISIBLE
        optionsSection.visibility = if (hasMedia) View.VISIBLE else View.GONE
        bottomActionBar.visibility = if (hasMedia) View.VISIBLE else View.GONE
        btnScrubData.isEnabled = hasMedia
        heroCard.contentDescription = getString(
            if (hasMedia) R.string.cd_hero_change else R.string.cd_hero_select
        )
    }

    private fun applySelectedUri(uri: Uri) {
        imageUri = uri
        cleanedImageUri = null
        btnShareImage.visibility = View.GONE
        btnSaveToVault.visibility = View.GONE
        chipCleanedBadge.visibility = View.GONE

        val mimeType = requireContext().contentResolver.getType(uri)
        val isVideo = mimeType?.startsWith("video/") == true || uri.toString().contains(".mp4", ignoreCase = true)

        if (isVideo) {
            statusText.text = getString(R.string.status_video_loaded)
            try {
                val retriever = android.media.MediaMetadataRetriever()
                retriever.setDataSource(requireContext(), uri)
                val bitmap = retriever.frameAtTime
                if (bitmap != null) {
                    imagePreview.setImageBitmap(bitmap)
                } else {
                    imagePreview.setImageURI(uri)
                }
                retriever.release()
            } catch (e: Exception) {
                imagePreview.setImageURI(uri)
            }
        } else {
            statusText.text = getString(R.string.status_image_loaded)
            imagePreview.setImageURI(uri)
        }

        renderSelectionUi()
        displayMetadata(uri)
    }

    private fun setupCustomPresetSpinner() {
        val presets = presetManager.getPresets()
        val list = mutableListOf("Eigene Presets wählen...") + presets.map { it.name } + listOf("+ Als Preset speichern...")
        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, list)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerCustomPresets.adapter = adapter

        spinnerCustomPresets.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                if (position == 0) return
                if (position == list.size - 1) {
                    showSavePresetDialog()
                    spinnerCustomPresets.setSelection(0)
                } else {
                    val preset = presets[position - 1]
                    editSpoofMake.setText(preset.make)
                    editSpoofModel.setText(preset.model)
                    editSpoofDate.setText(preset.date)
                    editSpoofLat.setText(preset.lat)
                    editSpoofLon.setText(preset.lon)
                    Toast.makeText(requireContext(), "Preset '${preset.name}' geladen", Toast.LENGTH_SHORT).show()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>) {}
        }
    }

    private fun showSavePresetDialog() {
        val builder = AlertDialog.Builder(requireContext())
        builder.setTitle("Eigenes Preset speichern")
        val input = EditText(requireContext()).apply { hint = "Preset Name (z.B. Mein Studio)" }
        builder.setView(input)
        builder.setPositiveButton("Speichern") { _, _ ->
            val name = input.text.toString().trim()
            if (name.isNotEmpty()) {
                val preset = CustomPreset(
                    name = name,
                    make = editSpoofMake.text.toString().trim(),
                    model = editSpoofModel.text.toString().trim(),
                    date = editSpoofDate.text.toString().trim(),
                    lat = editSpoofLat.text.toString().trim(),
                    lon = editSpoofLon.text.toString().trim()
                )
                presetManager.savePreset(preset)
                setupCustomPresetSpinner()
                Toast.makeText(requireContext(), "Preset gespeichert!", Toast.LENGTH_SHORT).show()
            }
        }
        builder.setNegativeButton("Abbrechen", null)
        builder.show()
    }

    fun setSelectedUriFromIntent(uri: Uri) {
        imageUri = uri
        if (view != null) {
            applySelectedUri(uri)
        }
    }

    private fun displayMetadata(uri: Uri) {
        try {
            requireContext().contentResolver.openInputStream(uri)?.use { inputStream ->
                val exif = ExifInterface(inputStream)
                val map = mutableMapOf<String, String>()

                @Suppress("DEPRECATION")
                val tags = arrayOf(
                    ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME,
                    ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
                    ExifInterface.TAG_SOFTWARE, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER,
                    ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FLASH,
                    ExifInterface.TAG_LENS_MAKE, ExifInterface.TAG_LENS_MODEL, ExifInterface.TAG_ORIENTATION,
                    ExifInterface.TAG_COLOR_SPACE, ExifInterface.TAG_IMAGE_WIDTH, ExifInterface.TAG_IMAGE_LENGTH
                )

                for (tag in tags) {
                    val attr = exif.getAttribute(tag)
                    if (attr != null) map[tag] = attr
                }

                val latLong = exif.latLong
                if (latLong != null) {
                    map["GPS_LATITUDE_LONGITUDE"] = "${latLong[0]}, ${latLong[1]}"
                }

                currentExifData = map

                val sb = StringBuilder()
                if (latLong != null) sb.append("📍 Standort: ${latLong[0]}, ${latLong[1]}\n")
                val make = exif.getAttribute(ExifInterface.TAG_MAKE)
                val model = exif.getAttribute(ExifInterface.TAG_MODEL)
                if (make != null || model != null) sb.append("📷 Kamera: $make $model\n")
                val date = exif.getAttribute(ExifInterface.TAG_DATETIME)
                if (date != null) sb.append("📅 Datum: $date\n")

                if (sb.isEmpty()) {
                    metadataText.text = getString(R.string.label_no_metadata)
                } else {
                    metadataText.text = sb.toString()
                }
                metadataCard.visibility = View.VISIBLE
            }
        } catch (e: Exception) {
            metadataCard.visibility = View.GONE
        }
    }

    private fun scrubAndSaveSingleImage(uri: Uri) {
        btnScrubData.isEnabled = false
        btnSelectImage.isEnabled = false
        progressBar.visibility = View.VISIBLE
        statusText.text = getString(R.string.status_cleaning)
        singleScrollView.post { singleScrollView.smoothScrollTo(0, 0) }

        lifecycleScope.launch {
            var resultUri: Uri? = null
            val ctx = requireContext()

            withContext(Dispatchers.IO) {
                resultUri = ExifScrubberEngine.processSingleImageInternal(
                    context = ctx,
                    sourceUri = uri,
                    fakeMake = editSpoofMake.text.toString().trim(),
                    fakeModel = editSpoofModel.text.toString().trim(),
                    fakeDate = editSpoofDate.text.toString().trim(),
                    latStr = editSpoofLat.text.toString().trim(),
                    lonStr = editSpoofLon.text.toString().trim(),
                    scrubGps = checkGps.isChecked,
                    scrubCamera = checkCamera.isChecked,
                    scrubDate = checkDate.isChecked,
                    checkCompress = checkCompress.isChecked,
                    pixelate = checkPixelate.isChecked
                )
            }

            withContext(Dispatchers.Main) {
                progressBar.visibility = View.GONE
                btnSelectImage.isEnabled = true

                if (resultUri != null) {
                    cleanedImageUri = resultUri
                    statusText.text = getString(R.string.status_done)
                    btnScrubData.isEnabled = true
                    btnShareImage.visibility = View.VISIBLE
                    btnSaveToVault.visibility = View.VISIBLE
                    chipCleanedBadge.visibility = View.VISIBLE
                    ExifScrubberEngine.triggerHapticFeedback(ctx)
                    historyManager.addHistoryItem(resultUri.toString(), true)
                    Toast.makeText(ctx, getString(R.string.save_success_toast), Toast.LENGTH_LONG).show()
                    singleScrollView.post { singleScrollView.smoothScrollTo(0, 0) }

                    // Feature 5: Vor/Nach-Vergleich Dialog
                    showComparisonDialog(uri, resultUri)

                    if (checkDeleteOriginal.isChecked) {
                        (activity as? MainActivity)?.deleteOriginalImage(uri)
                    }
                } else {
                    statusText.text = getString(R.string.error_scrubbing)
                    btnScrubData.isEnabled = true
                    historyManager.addHistoryItem(uri.toString(), false)
                }
            }
        }
    }

    private fun getTagRiskLevel(tag: String): Triple<String, String, String> {
        val upper = tag.uppercase()
        return when {
            upper.contains("GPS") || upper.contains("SERIAL") || upper.contains("UNIQUE_ID") ->
                Triple("HOHES RISIKO", "#D32F2F", "🔴")
            upper.contains("MAKE") || upper.contains("MODEL") || upper.contains("DATE") || upper.contains("TIME") || upper.contains("SOFTWARE") ->
                Triple("MITTLERES RISIKO", "#F57C00", "🟡")
            else ->
                Triple("NIEDRIGES RISIKO", "#388E3C", "🟢")
        }
    }

    private fun showComparisonDialog(originalUri: Uri, scrubbedUri: Uri) {
        try {
            val ctx = requireContext()
            val beforeExif = ctx.contentResolver.openInputStream(originalUri)?.use { ExifInterface(it) }
            val afterExif = ctx.contentResolver.openInputStream(scrubbedUri)?.use { ExifInterface(it) }

            val html = StringBuilder()
            val tags = listOf(
                ExifInterface.TAG_GPS_LATITUDE to "GPS Standort",
                ExifInterface.TAG_MAKE to "Kamera Hersteller",
                ExifInterface.TAG_MODEL to "Kamera Modell",
                ExifInterface.TAG_DATETIME to "Aufnahmedatum",
                ExifInterface.TAG_SOFTWARE to "Software / App"
            )

            for ((tag, label) in tags) {
                val beforeVal = beforeExif?.getAttribute(tag)
                val afterVal = afterExif?.getAttribute(tag)

                val (symbol, color, statusText) = when {
                    beforeVal != null && afterVal == null -> Triple("🔴", "#D32F2F", "ENTFERNT")
                    beforeVal != null && afterVal != null && beforeVal != afterVal -> Triple("🟡", "#F57C00", "GEÄNDERT")
                    beforeVal != null && beforeVal == afterVal -> Triple("🟢", "#388E3C", "BEHALTEN")
                    else -> Triple("⚪", "#757575", "KEIN TAG")
                }

                html.append("<b>$symbol $label ($tag)</b> - <font color='$color'><b>$statusText</b></font><br/>")
                html.append("<font color='#888888'>Vorher: ${beforeVal ?: "Kein Tag"}</font><br/>")
                html.append("<font color='#888888'>Nachher: ${afterVal ?: "Entfernt"}</font><br/><br/>")
            }

            val scrollView = android.widget.ScrollView(ctx).apply {
                setPadding(32, 24, 32, 24)
                addView(android.widget.TextView(ctx).apply {
                    text = androidx.core.text.HtmlCompat.fromHtml(html.toString(), androidx.core.text.HtmlCompat.FROM_HTML_MODE_LEGACY)
                    textSize = 13f
                })
            }

            AlertDialog.Builder(ctx)
                .setTitle("Vor / Nach-Vergleich (EXIF)")
                .setView(scrollView)
                .setPositiveButton(R.string.ok, null)
                .show()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun loadSavedPreferences() {
        val prefs = requireContext().getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        checkGps.isChecked = prefs.getBoolean("pref_check_gps", true)
        checkCamera.isChecked = prefs.getBoolean("pref_check_camera", true)
        checkDate.isChecked = prefs.getBoolean("pref_check_date", true)
        checkCompress.isChecked = prefs.getBoolean("pref_check_compress", false)
        checkDeleteOriginal.isChecked = prefs.getBoolean("pref_check_delete_original", false)
    }

    private fun setupPreferenceListeners() {
        val savePreferences = {
            requireContext().getSharedPreferences("app_prefs", Context.MODE_PRIVATE).edit()
                .putBoolean("pref_check_gps", checkGps.isChecked)
                .putBoolean("pref_check_camera", checkCamera.isChecked)
                .putBoolean("pref_check_date", checkDate.isChecked)
                .putBoolean("pref_check_compress", checkCompress.isChecked)
                .putBoolean("pref_check_delete_original", checkDeleteOriginal.isChecked)
                .apply()
        }
        checkGps.setOnCheckedChangeListener { _, _ -> savePreferences() }
        checkCamera.setOnCheckedChangeListener { _, _ -> savePreferences() }
        checkDate.setOnCheckedChangeListener { _, _ -> savePreferences() }
        checkCompress.setOnCheckedChangeListener { _, _ -> savePreferences() }
        checkDeleteOriginal.setOnCheckedChangeListener { _, _ -> savePreferences() }
    }

    companion object {
        private const val KEY_IMAGE_URI = "single_image_uri"
        private const val KEY_CLEANED_URI = "single_cleaned_uri"
    }
}

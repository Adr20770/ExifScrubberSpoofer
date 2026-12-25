package com.ADR20770.exifscrubberspoofer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BatchScrubFragment : Fragment() {

    private lateinit var btnSelectImages: MaterialButton
    private lateinit var batchEmptyCard: View
    private lateinit var batchProgressCard: View
    private lateinit var batchProgressText: TextView
    private lateinit var batchCurrentFileName: TextView
    private lateinit var batchProgressBar: ProgressBar
    private lateinit var batchResultText: TextView
    private lateinit var checkBatchRename: CheckBox
    private lateinit var editBatchRenamePattern: EditText

    private val CHANNEL_ID = "batch_progress_channel"
    private val NOTIFICATION_ID = 2077

    private val pickMultipleMediaContract = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            checkDuplicatesAndProcess(uris)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_batch_scrub, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        createNotificationChannel()

        btnSelectImages = view.findViewById(R.id.btnSelectImages)
        batchEmptyCard = view.findViewById(R.id.batchEmptyCard)
        batchProgressCard = view.findViewById(R.id.batchProgressCard)
        batchProgressText = view.findViewById(R.id.batchProgressText)
        batchCurrentFileName = view.findViewById(R.id.batchCurrentFileName)
        batchProgressBar = view.findViewById(R.id.batchProgressBar)
        batchResultText = view.findViewById(R.id.batchResultText)
        checkBatchRename = view.findViewById(R.id.checkBatchRename)
        editBatchRenamePattern = view.findViewById(R.id.editBatchRenamePattern)

        btnSelectImages.setOnClickListener {
            pickMultipleMediaContract.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
    }

    private fun checkDuplicatesAndProcess(uris: List<Uri>) {
        val ctx = requireContext()
        lifecycleScope.launch(Dispatchers.IO) {
            val uniqueUris = mutableListOf<Uri>()
            val seenSizes = mutableSetOf<Long>()
            var duplicateCount = 0

            for (uri in uris) {
                val size = try {
                    ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                } catch (_: Exception) {
                    -1L
                }
                if (size > 0 && seenSizes.contains(size)) {
                    duplicateCount++
                } else {
                    if (size > 0) seenSizes.add(size)
                    uniqueUris.add(uri)
                }
            }

            withContext(Dispatchers.Main) {
                if (duplicateCount > 0) {
                    AlertDialog.Builder(ctx)
                        .setTitle("Duplikate erkannt")
                        .setMessage("$duplicateCount Duplikat(e) in deiner Auswahl gefunden. Möchtest du diese überspringen?")
                        .setPositiveButton("Überspringen ($duplicateCount weglassen)") { _, _ ->
                            scrubAndSaveMultipleImages(uniqueUris)
                        }
                        .setNegativeButton("Alle verarbeiten") { _, _ ->
                            scrubAndSaveMultipleImages(uris)
                        }
                        .show()
                } else {
                    scrubAndSaveMultipleImages(uris)
                }
            }
        }
    }

    private fun scrubAndSaveMultipleImages(uris: List<Uri>) {
        btnSelectImages.isEnabled = false
        batchEmptyCard.visibility = View.GONE
        batchProgressCard.visibility = View.VISIBLE
        batchResultText.visibility = View.GONE
        batchProgressBar.max = uris.size
        batchProgressBar.progress = 0

        val ctx = requireContext()
        val prefs = ctx.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        val checkGps = prefs.getBoolean("pref_check_gps", true)
        val checkCamera = prefs.getBoolean("pref_check_camera", true)
        val checkDate = prefs.getBoolean("pref_check_date", true)
        val checkCompress = prefs.getBoolean("pref_check_compress", false)
        val checkDeleteOriginal = prefs.getBoolean("pref_check_delete_original", false)

        lifecycleScope.launch {
            var successCount = 0

            withContext(Dispatchers.IO) {
                for ((index, uri) in uris.withIndex()) {
                    val currentNum = index + 1
                    val progressMsg = "Bild $currentNum von ${uris.size} wird gereinigt..."

                    withContext(Dispatchers.Main) {
                        batchProgressText.text = getString(R.string.batch_progress_format, currentNum, uris.size)
                        batchCurrentFileName.text = uri.lastPathSegment ?: "Unbenannt"
                        batchProgressBar.progress = currentNum
                        showProgressNotification(progressMsg, currentNum, uris.size)
                    }

                    try {
                        val resultUri = ExifScrubberEngine.processSingleImageInternal(
                            context = ctx,
                            sourceUri = uri,
                            fakeMake = "",
                            fakeModel = "",
                            fakeDate = "",
                            latStr = "",
                            lonStr = "",
                            scrubGps = checkGps,
                            scrubCamera = checkCamera,
                            scrubDate = checkDate,
                            checkCompress = checkCompress
                        )

                        if (resultUri != null) {
                            successCount++
                            if (checkDeleteOriginal) {
                                withContext(Dispatchers.Main) {
                                    (activity as? MainActivity)?.deleteOriginalImage(uri)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }

            withContext(Dispatchers.Main) {
                btnSelectImages.isEnabled = true
                batchResultText.text = getString(R.string.batch_result_format, successCount, uris.size)
                batchResultText.visibility = View.VISIBLE
                ExifScrubberEngine.triggerHapticFeedback(ctx)
                showCompletionNotification("Alle $successCount Bilder erfolgreich bereinigt!")
                Toast.makeText(ctx, String.format(getString(R.string.batch_success_toast), successCount), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = "Batch Progress"
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(CHANNEL_ID, name, importance)
            val manager = requireContext().getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun showProgressNotification(msg: String, current: Int, max: Int) {
        try {
            val builder = NotificationCompat.Builder(requireContext(), CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setContentTitle("Stapel-Bereinigung")
                .setContentText(msg)
                .setProgress(max, current, false)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)

            NotificationManagerCompat.from(requireContext()).notify(NOTIFICATION_ID, builder.build())
        } catch (_: Exception) {}
    }

    private fun showCompletionNotification(msg: String) {
        try {
            val builder = NotificationCompat.Builder(requireContext(), CHANNEL_ID)
                .setSmallIcon(android.R.drawable.checkbox_on_background)
                .setContentTitle("Stapel-Bereinigung abgeschlossen")
                .setContentText(msg)
                .setProgress(0, 0, false)
                .setOngoing(false)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)

            NotificationManagerCompat.from(requireContext()).notify(NOTIFICATION_ID, builder.build())
        } catch (_: Exception) {}
    }
}

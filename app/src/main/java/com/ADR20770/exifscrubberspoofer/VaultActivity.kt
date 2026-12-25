package com.ADR20770.exifscrubberspoofer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.format.Formatter
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.text.DateFormat
import java.util.Date

class VaultActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "VaultActivity"
        private const val KEY_IMPORT_HANDLED = "vault_import_handled"
        private const val KEY_PENDING_IMPORT = "vault_pending_import"
    }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var lockContainer: View
    private lateinit var galleryContainer: View
    private lateinit var passLayout: TextInputLayout
    private lateinit var passInput: TextInputEditText
    private lateinit var btnUnlock: MaterialButton
    private lateinit var btnBiometric: MaterialButton
    private lateinit var unlockProgress: View
    private lateinit var rvVault: RecyclerView
    private lateinit var emptyContainer: View
    private lateinit var btnEmptyImport: MaterialButton
    private lateinit var fabAdd: FloatingActionButton
    private lateinit var importOverlay: View

    private var pendingImportUri: Uri? = null
    private var importHandled = false
    private var isImporting = false
    private var isUnlocking = false
    private var mediaOverlay: VaultMediaOverlay? = null

    private var pendingExportFile: File? = null

    private val createDocumentLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val fileToExport = pendingExportFile
        pendingExportFile = null
        if (uri != null && fileToExport != null && VaultManager.isUnlocked()) {
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    try {
                        contentResolver.openOutputStream(uri)?.use { outStream ->
                            VaultManager.exportEntryToStream(applicationContext, fileToExport, outStream)
                        } ?: false
                    } catch (_: Exception) { false }
                }
                if (ok) {
                    Toast.makeText(this@VaultActivity, "Erfolgreich im Dateimanager gespeichert!", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this@VaultActivity, "Fehler beim Speichern im Dateimanager!", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun launchExportDialog(file: File) {
        val options = arrayOf(
            "🖼️ In Galerie exportieren (Ordner: Pictures/ExifScrubber)",
            "📁 Im Dateimanager speichern (Ordner frei wählen)"
        )
        AlertDialog.Builder(this)
            .setTitle("Datei aus Tresor exportieren")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        lifecycleScope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                VaultManager.exportEntryToStorage(applicationContext, file)
                            }
                            if (isFinishing || isDestroyed) return@launch
                            if (ok) {
                                Toast.makeText(this@VaultActivity, "Erfolgreich in deine Galerie exportiert!\nOrdner: Pictures/ExifScrubber", Toast.LENGTH_LONG).show()
                            } else {
                                Toast.makeText(this@VaultActivity, "Fehler beim Exportieren!", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    1 -> {
                        pendingExportFile = file
                        val info = try { VaultManager.readEntryInfo(applicationContext, file) } catch (_: Exception) { null }
                        val suggestedName = info?.displayName ?: file.nameWithoutExtension
                        createDocumentLauncher.launch(suggestedName)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // System-Dateiauswahl (DocumentsUI) für beliebige Dateitypen: Fotos, Videos, Dokumente,
    // Archive, APKs usw. Beim Öffnen wird der Tresor gesperrt; nach der Auswahl wird erst
    // entsperrt und dann verschlüsselt importiert.
    private val pickFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (!::rvVault.isInitialized) return@registerForActivityResult
        if (uri == null) {
            renderState()
            return@registerForActivityResult
        }
        if (VaultManager.isUnlocked()) {
            importHandled = true
            pendingImportUri = null
            performImport(uri)
        } else {
            // Tresor ist während der Auswahl gesperrt worden (bzw. Activity neu gestartet):
            // URI merken, nach dem Entsperren automatisch verschlüsselt importieren.
            pendingImportUri = uri
            importHandled = false
            renderState()
        }
    }

    private val keyguardLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            unlockViaKeystore()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Screenshots, Bildschirmaufnahmen und Recents-Vorschau für den Tresor blockieren.
        // Release-Builds sind nicht debuggable und erzwingen FLAG_SECURE immer; nur Debug-Builds
        // dürfen für Entwicklungstests/Testscreenshots darauf verzichten.
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }

        if (!VaultManager.isInitialized(this)) {
            val importUri = intent.getStringExtra(VaultManager.EXTRA_IMPORT_URI)
            val setupIntent = Intent(this, VaultSetupActivity::class.java)
            if (importUri != null) setupIntent.putExtra(VaultManager.EXTRA_IMPORT_URI, importUri)
            startActivity(setupIntent)
            finish()
            return
        }

        setContentView(R.layout.activity_vault)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.vaultRoot)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        toolbar = findViewById(R.id.vaultToolbar)
        lockContainer = findViewById(R.id.vaultLockContainer)
        galleryContainer = findViewById(R.id.vaultGalleryContainer)
        passLayout = findViewById(R.id.vaultPassLayout)
        passInput = findViewById(R.id.vaultPassInput)
        btnUnlock = findViewById(R.id.btnVaultUnlock)
        btnBiometric = findViewById(R.id.btnVaultBiometric)
        unlockProgress = findViewById(R.id.vaultUnlockProgress)
        rvVault = findViewById(R.id.rvVault)
        emptyContainer = findViewById(R.id.vaultEmptyContainer)
        btnEmptyImport = findViewById(R.id.btnVaultEmptyImport)
        fabAdd = findViewById(R.id.fabVaultAdd)
        importOverlay = findViewById(R.id.vaultImportOverlay)

        mediaOverlay = VaultMediaOverlay(
            activity = this,
            onEntriesChanged = {
                if (VaultManager.isUnlocked() && !isFinishing && !isDestroyed) loadEntries()
            },
            onShowFileInfo = { file, info, noteRes ->
                if (!isFinishing && !isDestroyed) showFileInfoDialog(file, info, noteRes)
            }
        )

        toolbar.inflateMenu(R.menu.vault_menu)
        toolbar.setOnMenuItemClickListener { item -> handleMenu(item) }
        toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        rvVault.layoutManager = GridLayoutManager(this, 2)

        btnUnlock.setOnClickListener { attemptPassphraseUnlock() }
        passInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                attemptPassphraseUnlock()
                true
            } else false
        }
        btnBiometric.setOnClickListener { attemptQuickUnlock() }
        btnEmptyImport.setOnClickListener { launchImportPicker() }
        fabAdd.setOnClickListener { launchImportPicker() }

        importHandled = savedInstanceState?.getBoolean(KEY_IMPORT_HANDLED, false) ?: false
        pendingImportUri = if (importHandled) {
            null
        } else {
            savedInstanceState?.getString(KEY_PENDING_IMPORT)?.let { Uri.parse(it) }
                ?: intent.getStringExtra(VaultManager.EXTRA_IMPORT_URI)?.let { Uri.parse(it) }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (mediaOverlay?.handleBackPressed() == true) return
                finish()
            }
        })
    }

    override fun onStart() {
        super.onStart()
        if (::rvVault.isInitialized) renderState()
    }

    override fun onPause() {
        super.onPause()
        // Schon beim Verlassen des Vordergrunds (Home, Recents, App-Wechsel, Dateiauswahl) den
        // Sitzungsschlüssel verwerfen – es gibt bewusst keine Hintergrund-Entsperrung.
        if (!isChangingConfigurations) {
            lockSession()
        }
    }

    override fun onStop() {
        super.onStop()
        // Zusätzliche Absicherung, falls onPause nicht durchlief oder die Activity beendet wird.
        if (!isChangingConfigurations) {
            lockSession()
        }
    }

    private fun lockSession() {
        mediaOverlay?.closeAll()
        VaultManager.lock()
        if (::rvVault.isInitialized) clearSensitiveUi()
        if (isImporting) {
            // Laufender Import darf nach dem Sperren nicht mehr als "aktiv" gelten.
            isImporting = false
            pendingImportUri = null
            importHandled = true
        }
    }

    override fun onDestroy() {
        mediaOverlay?.closeAll()
        if (isFinishing && !isChangingConfigurations) {
            VaultManager.lock()
        }
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_IMPORT_HANDLED, importHandled)
        outState.putString(KEY_PENDING_IMPORT, pendingImportUri?.toString())
    }

    // ---------------------------------------------------------------------------------------------
    // Zustand / UI
    // ---------------------------------------------------------------------------------------------

    private fun renderState() {
        if (!VaultManager.isInitialized(this)) {
            val setupIntent = Intent(this, VaultSetupActivity::class.java)
            startActivity(setupIntent)
            finish()
            return
        }
        if (VaultManager.isUnlocked()) {
            showGallery()
        } else {
            showLockScreen()
        }
        updateMenuState()
    }

    private fun clearSensitiveUi() {
        if (!::rvVault.isInitialized) return
        mediaOverlay?.closeAll()
        rvVault.adapter = null
        galleryContainer.visibility = View.GONE
        lockContainer.visibility = View.VISIBLE
        if (::importOverlay.isInitialized) importOverlay.visibility = View.GONE
        updateMenuState()
    }

    private fun showLockScreen() {
        mediaOverlay?.closeAll()
        lockContainer.visibility = View.VISIBLE
        galleryContainer.visibility = View.GONE
        rvVault.adapter = null
        if (::importOverlay.isInitialized) importOverlay.visibility = View.GONE
        toolbar.subtitle = null
        passLayout.error = null
        passInput.setText("")
        isUnlocking = false
        setUnlockBusy(false)
        btnBiometric.visibility = if (VaultManager.isQuickUnlockEnabled(this)) View.VISIBLE else View.GONE
        updateMenuState()
    }

    private fun showGallery() {
        lockContainer.visibility = View.GONE
        galleryContainer.visibility = View.VISIBLE
        hideKeyboard()
        loadEntries()
        setImportBusy(isImporting)
        val uriToImport = pendingImportUri
        if (uriToImport != null && !importHandled) {
            pendingImportUri = null
            importHandled = true
            performImport(uriToImport)
        }
    }

    private fun setImportBusy(busy: Boolean) {
        if (!::fabAdd.isInitialized) return
        fabAdd.isEnabled = !busy
        btnEmptyImport.isEnabled = !busy
        importOverlay.visibility = if (busy && VaultManager.isUnlocked()) View.VISIBLE else View.GONE
    }

    private fun updateMenuState() {
        if (!::toolbar.isInitialized || toolbar.menu == null) return
        val unlocked = VaultManager.isUnlocked()
        toolbar.menu.findItem(R.id.action_vault_lock)?.isVisible = unlocked
        toolbar.menu.findItem(R.id.action_vault_change_pass)?.isVisible = unlocked
        val quickItem = toolbar.menu.findItem(R.id.action_vault_toggle_quick)
        quickItem?.isVisible = unlocked
        quickItem?.setTitle(
            if (VaultManager.isQuickUnlockEnabled(this)) R.string.vault_disable_quick_unlock
            else R.string.vault_enable_quick_unlock
        )
    }

    private fun loadEntries() {
        if (!VaultManager.isUnlocked()) return
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) { VaultManager.listEntries(applicationContext) }
            if (!VaultManager.isUnlocked() || isFinishing || isDestroyed) return@launch
            val empty = entries.isEmpty()
            emptyContainer.visibility = if (empty) View.VISIBLE else View.GONE
            rvVault.visibility = if (empty) View.GONE else View.VISIBLE
            rvVault.adapter = VaultAdapter(entries, this@VaultActivity) { entry ->
                mediaOverlay?.openViewer(entry)
            }
            toolbar.subtitle = getString(
                if (empty) R.string.vault_subtitle_empty else R.string.vault_subtitle_unlocked
            )
            updateMenuState()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Entsperren
    // ---------------------------------------------------------------------------------------------

    private fun setUnlockBusy(busy: Boolean) {
        btnUnlock.isEnabled = !busy
        btnBiometric.isEnabled = !busy
        passInput.isEnabled = !busy
        unlockProgress.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun attemptPassphraseUnlock() {
        if (isUnlocking) return
        val pass = passInput.text?.toString().orEmpty()
        if (pass.isEmpty()) {
            passLayout.error = getString(R.string.vault_enter_pass)
            return
        }
        passLayout.error = null
        hideKeyboard()
        isUnlocking = true
        setUnlockBusy(true)

        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                VaultManager.unlockWithPassphrase(applicationContext, pass)
            }
            isUnlocking = false
            if (isFinishing || isDestroyed) return@launch
            setUnlockBusy(false)
            if (ok) {
                passInput.setText("")
                onUnlocked()
            } else {
                passLayout.error = getString(R.string.vault_wrong_pass)
                passInput.requestFocus()
            }
        }
    }

    private fun attemptQuickUnlock() {
        if (!VaultManager.isQuickUnlockEnabled(this)) {
            showLockScreen()
            return
        }
        // BiometricPrompt unterstützt DEVICE_CREDENTIAL zusammen mit BIOMETRIC_STRONG erst ab API 30.
        // Auf Android 8-10 nutzen wir daher den System-Bestätigungsdialog (PIN/Muster/Passwort).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && VaultManager.canUseBiometricPrompt(this)) {
            val executor = ContextCompat.getMainExecutor(this)
            val prompt = BiometricPrompt(
                this,
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        super.onAuthenticationSucceeded(result)
                        unlockViaKeystore()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        super.onAuthenticationError(errorCode, errString)
                        if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                            errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON &&
                            errorCode != BiometricPrompt.ERROR_CANCELED
                        ) {
                            Toast.makeText(this@VaultActivity, errString, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            )
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle(getString(R.string.vault_unlock_title))
                .setSubtitle(getString(R.string.vault_biometric_subtitle))
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
                .build()
            try {
                prompt.authenticate(info)
            } catch (e: Exception) {
                Log.e(TAG, "Biometric prompt failed", e)
                Toast.makeText(this, R.string.vault_quick_unlock_failed, Toast.LENGTH_LONG).show()
            }
        } else {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
            val intent = km.createConfirmDeviceCredentialIntent(
                getString(R.string.vault_unlock_title),
                getString(R.string.vault_biometric_subtitle)
            )
            if (intent != null) {
                keyguardLauncher.launch(intent)
            } else {
                Toast.makeText(this, R.string.vault_quick_unlock_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun unlockViaKeystore() {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { VaultManager.unlockWithKeystore(applicationContext) }
            if (isFinishing || isDestroyed) return@launch
            if (ok) {
                onUnlocked()
            } else {
                passLayout.error = getString(R.string.vault_quick_unlock_failed)
                Toast.makeText(this@VaultActivity, R.string.vault_quick_unlock_failed, Toast.LENGTH_LONG).show()
                showLockScreen()
                passLayout.error = getString(R.string.vault_quick_unlock_failed)
            }
        }
    }

    private fun onUnlocked() {
        hideKeyboard()
        passLayout.error = null
        showGallery()
        updateMenuState()
    }

    // ---------------------------------------------------------------------------------------------
    // Import / Galerie / Vorschau
    // ---------------------------------------------------------------------------------------------

    private data class PreviewPayload(
        val info: VaultFileInfo,
        val bitmap: Bitmap?,
        val noteRes: Int?
    )

    private fun launchImportPicker() {
        if (!VaultManager.isUnlocked() || isImporting) return
        pickFileLauncher.launch(arrayOf("*/*"))
    }

    private fun performImport(uri: Uri) {
        if (!VaultManager.isUnlocked()) {
            pendingImportUri = uri
            importHandled = false
            return
        }
        if (isImporting) {
            pendingImportUri = uri
            importHandled = false
            return
        }
        isImporting = true
        setImportBusy(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    Result.success(VaultManager.importFromUri(applicationContext, uri))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            isImporting = false
            if (isFinishing || isDestroyed) return@launch
            setImportBusy(false)
            if (result.isSuccess) {
                Toast.makeText(this@VaultActivity, R.string.toast_saved_to_vault, Toast.LENGTH_LONG).show()
                if (VaultManager.isUnlocked()) loadEntries()
            } else {
                val error = result.exceptionOrNull()
                Log.e(TAG, "Vault import failed", error)
                if (VaultManager.isUnlocked()) {
                    val message = if (error is VaultFileTooLargeException) {
                        getString(
                            R.string.vault_import_too_large,
                            Formatter.formatShortFileSize(this@VaultActivity, VaultManager.MAX_IMPORT_BYTES)
                        )
                    } else {
                        getString(R.string.vault_import_error)
                    }
                    Toast.makeText(this@VaultActivity, message, Toast.LENGTH_LONG).show()
                }
            }
            val queued = pendingImportUri
            if (queued != null && !importHandled && VaultManager.isUnlocked()) {
                pendingImportUri = null
                importHandled = true
                performImport(queued)
            }
        }
    }

    private fun showEntryPreview(file: File) {
        if (!VaultManager.isUnlocked()) return
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                try {
                    val info = VaultManager.readEntryInfo(applicationContext, file)
                    val isImage = info.mimeType.startsWith("image/", ignoreCase = true)
                    if (!isImage) {
                        PreviewPayload(info, null, R.string.vault_preview_unavailable)
                    } else if (info.sizeBytes > VaultManager.MAX_IMAGE_PREVIEW_BYTES) {
                        PreviewPayload(info, null, R.string.vault_preview_image_too_large)
                    } else {
                        val data = VaultManager.readEntry(applicationContext, file)
                        val bitmap = decodeVaultBitmap(data.bytes, 1600, 2400)
                        if (bitmap == null) {
                            PreviewPayload(info, null, R.string.vault_preview_unavailable)
                        } else {
                            PreviewPayload(info, bitmap, null)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Preview failed", e)
                    null
                }
            }
            if (isFinishing || isDestroyed || !VaultManager.isUnlocked()) {
                loaded?.bitmap?.recycle()
                return@launch
            }
            if (loaded == null) {
                Toast.makeText(this@VaultActivity, R.string.vault_preview_error, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val bitmap = loaded.bitmap
            if (bitmap != null) {
                showImagePreviewDialog(file, loaded.info, bitmap)
            } else {
                showFileInfoDialog(file, loaded.info, loaded.noteRes ?: R.string.vault_preview_unavailable)
            }
        }
    }

    private fun showImagePreviewDialog(file: File, meta: VaultFileInfo, bitmap: Bitmap) {
        val density = resources.displayMetrics.density
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding((16 * density).toInt(), (8 * density).toInt(), (16 * density).toInt(), 0)
        }
        val imageView = ImageView(this).apply {
            setImageBitmap(bitmap)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val info = TextView(this).apply {
            text = getString(
                R.string.vault_preview_info,
                Formatter.formatShortFileSize(this@VaultActivity, meta.sizeBytes),
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(meta.addedAt))
            )
            textSize = 13f
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            gravity = Gravity.CENTER
            setPadding(0, (10 * density).toInt(), 0, (4 * density).toInt())
        }
        container.addView(imageView)
        container.addView(info)

        val dialog = AlertDialog.Builder(this)
            .setTitle(meta.displayName)
            .setView(container)
            .setPositiveButton(R.string.ok, null)
            .setNeutralButton(R.string.vault_delete) { _, _ -> confirmDelete(file) }
            .show()
        dialog.setOnDismissListener {
            imageView.setImageDrawable(null)
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun showFileInfoDialog(file: File, info: VaultFileInfo, noteRes: Int?) {
        val typeLabel = vaultTypeLabel(info.mimeType, info.displayName)
        val baseInfo = getString(
            R.string.vault_file_info,
            typeLabel,
            Formatter.formatShortFileSize(this, info.sizeBytes),
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(info.addedAt))
        )
        val details = if (noteRes != null) baseInfo + "\n\n" + getString(noteRes) else baseInfo
        AlertDialog.Builder(this)
            .setTitle(info.displayName)
            .setMessage(details)
            .setPositiveButton("Exportieren") { _, _ -> launchExportDialog(file) }
            .setNegativeButton(R.string.vault_delete) { _, _ -> confirmDelete(file) }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    private fun vaultTypeLabel(mime: String, name: String): String {
        val m = mime.lowercase()
        val ext = name.substringAfterLast('.', "").lowercase()
        val labelRes = when {
            ext in setOf("apk", "xapk", "apks", "aab") ||
                m == "application/vnd.android.package-archive" -> R.string.vault_type_apk
            m.startsWith("image/") -> R.string.vault_type_image
            m.startsWith("video/") -> R.string.vault_type_video
            m.startsWith("audio/") -> R.string.vault_type_audio
            m == "application/pdf" -> R.string.vault_type_pdf
            m.startsWith("text/") -> R.string.vault_type_text
            m == "application/zip" || m == "application/x-zip-compressed" ||
                m == "application/vnd.rar" || m == "application/x-7z-compressed" ||
                m == "application/x-tar" || m == "application/gzip" ||
                m == "application/x-bzip2" || m == "application/x-xz" ||
                m == "application/java-archive" ||
                ext in setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "jar") -> R.string.vault_type_archive
            m == "application/msword" || m.startsWith("application/vnd.openxmlformats-officedocument.") ||
                m.startsWith("application/vnd.ms-") || m.startsWith("application/vnd.oasis.opendocument.") ||
                m == "application/rtf" || m == "application/epub+zip" -> R.string.vault_type_document
            else -> R.string.vault_type_other
        }
        return getString(labelRes)
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this)
            .setTitle(R.string.vault_delete_title)
            .setMessage(R.string.vault_delete_confirm)
            .setPositiveButton(R.string.vault_delete) { _, _ ->
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) { VaultManager.deleteEntry(applicationContext, file) }
                    if (isFinishing || isDestroyed) return@launch
                    if (ok) {
                        Toast.makeText(this@VaultActivity, R.string.vault_deleted_toast, Toast.LENGTH_SHORT).show()
                        if (VaultManager.isUnlocked()) loadEntries()
                    } else {
                        Toast.makeText(this@VaultActivity, R.string.vault_delete_error, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------------------------------------
    // Menü
    // ---------------------------------------------------------------------------------------------

    private fun handleMenu(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_vault_lock -> {
                VaultManager.lock()
                clearSensitiveUi()
                showLockScreen()
                Toast.makeText(this, R.string.vault_locked_toast, Toast.LENGTH_SHORT).show()
                true
            }
            R.id.action_vault_change_pass -> {
                showChangePassphraseDialog()
                true
            }
            R.id.action_vault_toggle_quick -> {
                toggleQuickUnlock()
                true
            }
            else -> false
        }
    }

    private fun toggleQuickUnlock() {
        if (!VaultManager.isUnlocked()) return
        if (VaultManager.isQuickUnlockEnabled(this)) {
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) { VaultManager.disableQuickUnlock(applicationContext) }
                if (isFinishing || isDestroyed) return@launch
                updateMenuState()
                Toast.makeText(
                    this@VaultActivity,
                    if (ok) R.string.vault_quick_disabled else R.string.vault_quick_enable_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
            return
        }
        if (!VaultManager.isDeviceSecure(this)) {
            AlertDialog.Builder(this)
                .setTitle(R.string.vault_no_screen_lock_title)
                .setMessage(R.string.vault_no_screen_lock_msg)
                .setPositiveButton(R.string.vault_open_settings) { _, _ ->
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS))
                    } catch (_: Exception) {
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { VaultManager.enableQuickUnlock(applicationContext) }
            if (isFinishing || isDestroyed) return@launch
            updateMenuState()
            Toast.makeText(
                this@VaultActivity,
                if (ok) R.string.vault_quick_enabled else R.string.vault_quick_enable_failed,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showChangePassphraseDialog() {
        if (!VaultManager.isUnlocked()) return
        val density = resources.displayMetrics.density

        fun addPasswordField(container: LinearLayout, hintRes: Int): Pair<TextInputLayout, TextInputEditText> {
            val til = TextInputLayout(this).apply {
                hint = getString(hintRes)
                endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
                isErrorEnabled = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * density).toInt() }
            }
            val et = TextInputEditText(til.context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                maxLines = 1
            }
            til.addView(et)
            container.addView(til)
            return til to et
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * density).toInt(), (8 * density).toInt(), (20 * density).toInt(), 0)
        }
        val (currentTil, currentEt) = addPasswordField(container, R.string.vault_change_pass_current)
        val (newTil, newEt) = addPasswordField(container, R.string.vault_change_pass_new)
        val (confirmTil, confirmEt) = addPasswordField(container, R.string.vault_pass_confirm)

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.vault_change_pass_title)
            .setView(container)
            .setPositiveButton(R.string.vault_change_pass_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positive.setOnClickListener {
                val current = currentEt.text?.toString().orEmpty()
                val newPass = newEt.text?.toString().orEmpty()
                val confirm = confirmEt.text?.toString().orEmpty()
                currentTil.error = null
                newTil.error = null
                confirmTil.error = null
                if (current.isEmpty()) {
                    currentTil.error = getString(R.string.vault_enter_pass)
                    return@setOnClickListener
                }
                if (newPass.length < 8) {
                    newTil.error = getString(R.string.vault_pass_too_short)
                    return@setOnClickListener
                }
                if (newPass != confirm) {
                    confirmTil.error = getString(R.string.vault_pass_mismatch)
                    return@setOnClickListener
                }
                positive.isEnabled = false
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        VaultManager.changePassphrase(applicationContext, current, newPass)
                    }
                    if (isFinishing || isDestroyed) return@launch
                    positive.isEnabled = true
                    if (ok) {
                        if (dialog.isShowing) dialog.dismiss()
                        Toast.makeText(this@VaultActivity, R.string.vault_change_pass_success, Toast.LENGTH_SHORT).show()
                    } else {
                        currentTil.error = getString(R.string.vault_wrong_pass)
                    }
                }
            }
        }
        dialog.show()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(passInput.windowToken, 0)
    }
}

class VaultAdapter(
    private val entries: List<VaultEntry>,
    private val activity: AppCompatActivity,
    private val onItemClick: (VaultEntry) -> Unit
) : RecyclerView.Adapter<VaultAdapter.ViewHolder>() {

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val thumb: ImageView = view.findViewById(R.id.vaultPhotoThumb)
        val icon: ImageView = view.findViewById(R.id.vaultFileIcon)
        val name: TextView = view.findViewById(R.id.vaultFileName)
        val meta: TextView = view.findViewById(R.id.vaultFileMeta)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_vault_photo, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val entry = entries[position]
        val file = entry.file
        holder.thumb.tag = file.absolutePath
        holder.thumb.visibility = View.GONE
        holder.thumb.setImageDrawable(null)
        holder.icon.visibility = View.VISIBLE
        holder.name.text = entry.displayName ?: file.nameWithoutExtension
        holder.meta.text = ""
        holder.itemView.setOnClickListener { onItemClick(entry) }

        activity.lifecycleScope.launch {
            val loaded: Pair<VaultFileInfo, Bitmap?>? = withContext(Dispatchers.IO) {
                try {
                    val info = VaultManager.readEntryInfo(activity.applicationContext, file)
                    var bitmap: Bitmap? = null
                    if (info.mimeType.startsWith("image/", ignoreCase = true) &&
                        info.sizeBytes <= VaultManager.MAX_IMAGE_PREVIEW_BYTES
                    ) {
                        try {
                            val data = VaultManager.readEntry(activity.applicationContext, file)
                            bitmap = decodeVaultBitmap(data.bytes, 400, 400)
                        } catch (_: Exception) {
                        }
                    }
                    info to bitmap
                } catch (_: Exception) {
                    null
                }
            }
            if (holder.thumb.tag != file.absolutePath) {
                loaded?.second?.recycle()
                return@launch
            }
            if (loaded == null) return@launch
            val (info, bitmap) = loaded
            holder.name.text = info.displayName
            holder.meta.text = Formatter.formatShortFileSize(activity, info.sizeBytes)
            if (bitmap != null) {
                holder.icon.visibility = View.GONE
                holder.thumb.visibility = View.VISIBLE
                holder.thumb.scaleType = ImageView.ScaleType.CENTER_CROP
                holder.thumb.setImageBitmap(bitmap)
            }
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        holder.thumb.tag = null
        holder.thumb.setImageDrawable(null)
    }

    override fun getItemCount(): Int = entries.size
}

internal fun decodeVaultBitmap(bytes: ByteArray, reqWidth: Int, reqHeight: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    val options = BitmapFactory.Options().apply {
        inSampleSize = calculateVaultSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    val orientation = try {
        ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }
    return if (orientation == ExifInterface.ORIENTATION_NORMAL) {
        bitmap
    } else {
        ExifScrubberEngine.rotateBitmapIfNeeded(bitmap, orientation)
    }
}

private fun calculateVaultSampleSize(width: Int, height: Int, reqWidth: Int, reqHeight: Int): Int {
    var inSampleSize = 1
    if (height > reqHeight || width > reqWidth) {
        val halfHeight = height / 2
        val halfWidth = width / 2
        while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
            inSampleSize *= 2
        }
    }
    return inSampleSize
}

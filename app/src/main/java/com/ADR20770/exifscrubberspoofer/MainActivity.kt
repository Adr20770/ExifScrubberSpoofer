package com.ADR20770.exifscrubberspoofer

import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.app.DownloadManager
import android.database.Cursor
import android.os.Environment
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.text.format.Formatter
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.Toolbar
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton

class MainActivity : AppCompatActivity() {

    private companion object {
        private const val TAG = "MainActivity"
        private const val UPDATE_API_URL =
            "https://api.github.com/repos/Adr20770/ExifScrubberSpoofer/releases/latest"
        private const val UPDATE_APK_NAME = "update.apk"
        private const val APK_MIME = "application/vnd.android.package-archive"
    }

    private data class UpdateRelease(
        val tag: String,
        val version: List<Int>,
        val assetName: String,
        val downloadUrl: String,
        val sizeBytes: Long
    )

    private class UpdateHttpException(val statusCode: Int) : Exception("HTTP $statusCode")

    private lateinit var bottomNav: BottomNavigationView
    private lateinit var singleScrubFragment: SingleScrubFragment
    private lateinit var batchScrubFragment: BatchScrubFragment
    private lateinit var toolsFragment: ToolsFragment
    private lateinit var activeFragment: Fragment

    private var updateCheckRunning = false
    private var updateProgressDialog: AlertDialog? = null
    private var updateDownloadReceiver: android.content.BroadcastReceiver? = null
    private var activeUpdateDownloadId = -1L
    private var pendingUpdateInstallFile: File? = null
    private var awaitingInstallPermission = false

    // Launcher für die System-Löschbestätigung (Android 11+)
    private val deleteRequestLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            Log.i(TAG, "Originalfoto erfolgreich gelöscht.")
            Toast.makeText(this, getString(R.string.toast_delete_success), Toast.LENGTH_SHORT).show()
        } else {
            Log.w(TAG, "Löschen durch Nutzer abgebrochen.")
            Toast.makeText(this, getString(R.string.toast_delete_cancelled), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // A1: Theme-Auswahl vor super.onCreate/setContentView
        ThemeHelper.applyTheme(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_main)

        // A1 & Item 7: Edge-to-Edge Insets auf Root-Layout anwenden
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootLayout)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, 0)
            insets
        }

        val toolbar: Toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        toolbar.setNavigationOnClickListener { v ->
            val popup = androidx.appcompat.widget.PopupMenu(this, v)
            popup.menuInflater.inflate(R.menu.drawer_menu, popup.menu)
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.drawer_faq -> {
                        showFaqDialog()
                        true
                    }
                    R.id.drawer_github -> {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Adr20770/ExifScrubberSpoofer"))
                        startActivity(intent)
                        true
                    }
                    R.id.drawer_share_app -> {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, getString(R.string.share_app_text))
                        }
                        startActivity(Intent.createChooser(intent, getString(R.string.menu_share_app)))
                        true
                    }
                    R.id.drawer_welcome -> {
                        showIntroDialog()
                        true
                    }
                    else -> false
                }
            }
            popup.show()
        }

        if (checkFirstRun()) return

        bottomNav = findViewById(R.id.bottomNavigation)

        // Fragments initialisieren & nach Config-Change auflösen (Fix 2)
        if (savedInstanceState == null) {
            singleScrubFragment = SingleScrubFragment()
            batchScrubFragment = BatchScrubFragment()
            toolsFragment = ToolsFragment()
            activeFragment = singleScrubFragment
            supportFragmentManager.beginTransaction()
                .add(R.id.fragment_container, toolsFragment, "3").hide(toolsFragment)
                .add(R.id.fragment_container, batchScrubFragment, "2").hide(batchScrubFragment)
                .add(R.id.fragment_container, singleScrubFragment, "1")
                .commit()
        } else {
            singleScrubFragment = supportFragmentManager.findFragmentByTag("1") as? SingleScrubFragment ?: SingleScrubFragment()
            batchScrubFragment = supportFragmentManager.findFragmentByTag("2") as? BatchScrubFragment ?: BatchScrubFragment()
            toolsFragment = supportFragmentManager.findFragmentByTag("3") as? ToolsFragment ?: ToolsFragment()
            activeFragment = when (bottomNav.selectedItemId) {
                R.id.nav_batch -> batchScrubFragment
                R.id.nav_tools -> toolsFragment
                else -> singleScrubFragment
            }
        }

        // A2: Bottom Navigation 3 Tabs Listener
        bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_single -> {
                    supportFragmentManager.beginTransaction().hide(activeFragment).show(singleScrubFragment).commit()
                    activeFragment = singleScrubFragment
                    true
                }
                R.id.nav_batch -> {
                    supportFragmentManager.beginTransaction().hide(activeFragment).show(batchScrubFragment).commit()
                    activeFragment = batchScrubFragment
                    true
                }
                R.id.nav_tools -> {
                    supportFragmentManager.beginTransaction().hide(activeFragment).show(toolsFragment).commit()
                    activeFragment = toolsFragment
                    true
                }
                else -> false
            }
        }

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == Intent.ACTION_SEND && intent.type?.startsWith("image/") == true) {
            val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
            streamUri?.let { uri ->
                if (::bottomNav.isInitialized && ::singleScrubFragment.isInitialized) {
                    bottomNav.selectedItemId = R.id.nav_single
                    singleScrubFragment.setSelectedUriFromIntent(uri)
                }
            }
        } else {
            when (intent.action) {
                "com.ADR20770.exifscrubberspoofer.ACTION_BATCH" -> {
                    if (::bottomNav.isInitialized) bottomNav.selectedItemId = R.id.nav_batch
                }
                "com.ADR20770.exifscrubberspoofer.ACTION_TOOLS" -> {
                    if (::bottomNav.isInitialized) bottomNav.selectedItemId = R.id.nav_tools
                }
            }
        }
    }

    internal fun deleteOriginalImage(uri: Uri) {
        lifecycleScope.launch(Dispatchers.Main) {
            try {
                if (DocumentsContract.isDocumentUri(this@MainActivity, uri)) {
                    try {
                        if (DocumentsContract.deleteDocument(contentResolver, uri)) {
                            Toast.makeText(this@MainActivity, getString(R.string.toast_delete_success), Toast.LENGTH_SHORT).show()
                            return@launch
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "DocumentsContract.deleteDocument failed for $uri", e)
                    }
                }

                val mediaUri = ExifScrubberEngine.getMediaStoreUriFromPickerUri(this@MainActivity, uri) ?: uri

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        val pendingIntent = MediaStore.createDeleteRequest(contentResolver, listOf(mediaUri))
                        deleteRequestLauncher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
                    } catch (e: Exception) {
                        Log.e(TAG, "createDeleteRequest failed for $mediaUri, trying direct delete", e)
                        try {
                            contentResolver.delete(mediaUri, null, null)
                            Toast.makeText(this@MainActivity, getString(R.string.toast_delete_success), Toast.LENGTH_SHORT).show()
                        } catch (secEx: Exception) {
                            Log.e(TAG, "Direct delete failed for $mediaUri", secEx)
                            Toast.makeText(this@MainActivity, "Originalfoto konnte nicht gelöscht werden (Photo Picker Schutz).", Toast.LENGTH_LONG).show()
                        }
                    }
                } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                    try {
                        contentResolver.delete(mediaUri, null, null)
                        Toast.makeText(this@MainActivity, getString(R.string.toast_delete_success), Toast.LENGTH_SHORT).show()
                    } catch (e: android.app.RecoverableSecurityException) {
                        deleteRequestLauncher.launch(IntentSenderRequest.Builder(e.userAction.actionIntent.intentSender).build())
                    } catch (e: Exception) {
                        Log.e(TAG, "Android 10 delete failed", e)
                    }
                } else {
                    contentResolver.delete(mediaUri, null, null)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_delete_success), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete original image $uri", e)
            }
        }
    }

    internal fun shareImage(uri: Uri) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.btn_share_image)))
    }

    internal fun exportPrivacyReport() {
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
        val sb = StringBuilder()
        sb.append("=== EXIF PRIVACY AUDIT REPORT ===\n")
        sb.append("Date: ${java.util.Date()}\n")
        sb.append("Processing: 100% Local (GDPR Compliant)\n\n")
        sb.append("Executed Actions:\n")

        if (prefs.getBoolean("pref_check_camera", true)) {
            sb.append("• Camera Data: Scrubbed / Sanitized\n")
        }
        if (prefs.getBoolean("pref_check_date", true)) {
            sb.append("• Timestamp: Cleared / Sanitized\n")
        }
        if (prefs.getBoolean("pref_check_gps", true)) {
            sb.append("• GPS Location: Scrubbed / Sanitized\n")
        }
        if (prefs.getBoolean("pref_check_compress", false)) {
            sb.append("• Storage Optimization: JPEG 85% Compressed\n")
        }
        if (prefs.getBoolean("pref_check_delete_original", false)) {
            sb.append("• Original File: System Deletion Requested\n")
        }
        sb.append("================================")

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.report_title))
            putExtra(Intent.EXTRA_TEXT, sb.toString())
        }
        startActivity(Intent.createChooser(intent, getString(R.string.btn_export_report)))
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu?): Boolean {
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_check_updates -> {
                checkForUpdates(interactive = true)
                true
            }
            R.id.action_encrypted_vault -> {
                openEncryptedVault()
                true
            }
            R.id.action_info -> {
                showAppInfoDialog()
                true
            }
            R.id.action_language -> {
                showLanguageDialog()
                true
            }
            R.id.action_text_size -> {
                showTextSizeDialog()
                true
            }
            R.id.action_theme -> {
                showThemeDialog()
                true
            }
            R.id.action_privacy_policy -> {
                showPrivacyPolicyDialog()
                true
            }
            R.id.action_imprint -> {
                showImprintDialog()
                true
            }
            R.id.action_pdf_tools -> {
                bottomNav.selectedItemId = R.id.nav_tools
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun showFaqDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.faq_dialog_title)
            .setMessage(getText(R.string.faq_dialog_message))
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    private fun showTextSizeDialog() {
        val sizes = arrayOf(
            getString(R.string.text_size_small),
            getString(R.string.text_size_normal),
            getString(R.string.text_size_large)
        )
        val multipliers = arrayOf(0.85f, 1.0f, 1.25f)

        AlertDialog.Builder(this)
            .setTitle(R.string.menu_text_size)
            .setItems(sizes) { _, which ->
                val mult = multipliers[which]
                getSharedPreferences("app_prefs", MODE_PRIVATE).edit()
                    .putFloat("pref_text_size_multiplier", mult)
                    .apply()
                setTextSizeMultiplier(mult)
            }
            .show()
    }

    private fun setTextSizeMultiplier(multiplier: Float) {
        val root = findViewById<ViewGroup>(android.R.id.content)
        applyTextSizeRecursive(root, multiplier)
    }

    private fun applyTextSizeRecursive(view: View, multiplier: Float) {
        if (view is TextView && view !is MaterialButton) {
            val baseSize = 16f
            view.textSize = baseSize * multiplier
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                applyTextSizeRecursive(view.getChildAt(i), multiplier)
            }
        }
    }

    private fun openEncryptedVault() {
        val target = if (VaultManager.isInitialized(this)) {
            VaultActivity::class.java
        } else {
            VaultSetupActivity::class.java
        }
        startActivity(Intent(this, target))
    }

    // Früherer, unsicherer Setup-Dialog: leitet jetzt auf den echten Tresor-Assistenten um.
    private fun showEncryptedVaultSetupDialog() {
        openEncryptedVault()
    }

    private fun showLanguageDialog(isFirstTime: Boolean = false) {
        val languages = arrayOf(
            getString(R.string.lang_de),
            getString(R.string.lang_en),
            getString(R.string.lang_es),
            getString(R.string.lang_fr)
        )
        val codes = arrayOf("de", "en", "es", "fr")

        AlertDialog.Builder(this)
            .setTitle(if (isFirstTime) R.string.select_language_title else R.string.select_language)
            .setItems(languages) { _, which ->
                val localeCode = codes[which]
                val appLocale: LocaleListCompat = LocaleListCompat.forLanguageTags(localeCode)

                getSharedPreferences("app_prefs", MODE_PRIVATE).edit()
                    .putBoolean("app_language_set", true)
                    .commit()

                AppCompatDelegate.setApplicationLocales(appLocale)
                Toast.makeText(this, languages[which], Toast.LENGTH_SHORT).show()

                if (isFirstTime) {
                    // Bei geänderter Sprache wird die Activity von AppCompat neu erstellt und
                    // checkFirstRun() öffnet das Onboarding. Bleibt die Sprache gleich, gibt es
                    // keine Recreation – dann starten wir das Onboarding selbst.
                    window.decorView.postDelayed({
                        if (!isFinishing && !isDestroyed && !isChangingConfigurations) {
                            startActivity(Intent(this, OnboardingActivity::class.java))
                            finish()
                        }
                    }, 400L)
                }
            }
            .setCancelable(!isFirstTime)
            .show()
    }

    private fun showAppInfoDialog() {
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        val version = packageInfo.versionName
        val build = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode.toString()
        } else {
            packageInfo.versionCode.toString()
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_app_info_title)
            .setMessage("${getString(R.string.app_version_label)} $version\n${getString(R.string.build_version_label)} $build")
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    private fun showThemeDialog() {
        val themes = arrayOf(
            getString(R.string.theme_system),
            getString(R.string.theme_light),
            getString(R.string.theme_dark),
            getString(R.string.theme_oled)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.theme_dialog_title)
            .setItems(themes) { _, which ->
                val prefs = getSharedPreferences(ThemeHelper.PREFS_NAME, MODE_PRIVATE)
                val oldChoice = prefs.getInt(ThemeHelper.KEY_THEME_CHOICE, ThemeHelper.THEME_SYSTEM)
                if (oldChoice == which) return@setItems

                prefs.edit().putInt(ThemeHelper.KEY_THEME_CHOICE, which).apply()

                val newMode = ThemeHelper.nightModeFor(which)
                val desiredNight = ThemeHelper.isNightTheme(which, this)
                val currentNight =
                    (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                val oledChanged = (oldChoice == ThemeHelper.THEME_OLED) != (which == ThemeHelper.THEME_OLED)

                AppCompatDelegate.setDefaultNightMode(newMode)
                if (desiredNight != currentNight) {
                    // AppCompatDelegate stellt die Activity wegen der Tag/Nacht-Konfiguration selbst neu auf.
                } else if (oledChanged) {
                    // Gleiche Tag/Nacht-Konfiguration, aber anderes Theme-Ressourcen-Set (OLED <-> Standard).
                    recreate()
                }
            }
            .show()
    }

    /**
     * Erststart-Reihenfolge: Sprache -> Onboarding (inkl. Datenschutz-Hinweis & Design).
     * Liefert true, wenn die Activity beendet wird und onCreate früh verlassen werden kann.
     */
    private fun checkFirstRun(): Boolean {
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
        val languageSet = prefs.getBoolean("app_language_set", false)

        if (!languageSet) {
            showLanguageDialog(isFirstTime = true)
            return false
        }

        val onboardingCompleted = prefs.getBoolean("pref_onboarding_completed", false)
        if (!onboardingCompleted) {
            startActivity(Intent(this, OnboardingActivity::class.java))
            finish()
            return true
        }

        val gdprAccepted = prefs.getBoolean("gdpr_consent_given", false)
        val showIntroAlways = prefs.getBoolean("show_intro_always", false)
        val isFirstRun = prefs.getBoolean("is_first_run", true)

        if (!gdprAccepted) {
            showGdprConsentDialog()
        } else if (isFirstRun || showIntroAlways) {
            showIntroDialog()
        }
        return false
    }

    private fun showGdprConsentDialog() {
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)

        AlertDialog.Builder(this)
            .setTitle(R.string.gdpr_dialog_title)
            .setMessage(getText(R.string.gdpr_dialog_message))
            .setPositiveButton(R.string.btn_accept) { _, _ ->
                prefs.edit().putBoolean("gdpr_consent_given", true).apply()
                val showIntroAlways = prefs.getBoolean("show_intro_always", false)
                val isFirstRun = prefs.getBoolean("is_first_run", true)
                if (isFirstRun || showIntroAlways) {
                    showIntroDialog()
                }
            }
            .setNeutralButton(R.string.btn_read_privacy_policy) { _, _ ->
                showPrivacyPolicyDialog {
                    showGdprConsentDialog()
                }
            }
            .setCancelable(false)
            .show()
    }

    private fun showPrivacyPolicyDialog(onDismiss: (() -> Unit)? = null) {
        AlertDialog.Builder(this)
            .setTitle(R.string.privacy_policy_title)
            .setMessage(getText(R.string.privacy_policy_message))
            .setPositiveButton(R.string.ok) { dialog, _ ->
                dialog.dismiss()
                onDismiss?.invoke()
            }
            .setOnCancelListener {
                onDismiss?.invoke()
            }
            .show()
    }

    private fun showImprintDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.imprint_title)
            .setMessage(getText(R.string.imprint_message))
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    private fun showIntroDialog() {
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
        val checkBox = CheckBox(this).apply {
            text = getString(R.string.intro_show_every_time)
            isChecked = prefs.getBoolean("show_intro_always", false)
            setPadding(64, 32, 64, 32)
            setTextColor(com.google.android.material.color.MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface))
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.intro_title)
            .setMessage(getText(R.string.intro_message))
            .setView(checkBox)
            .setPositiveButton(R.string.intro_get_started) { _, _ ->
                prefs.edit()
                    .putBoolean("is_first_run", false)
                    .putBoolean("show_intro_always", checkBox.isChecked)
                    .apply()
            }
            .setCancelable(false)
            .show()
    }

    override fun onResume() {
        super.onResume()
        if (awaitingInstallPermission) {
            awaitingInstallPermission = false
            val file = pendingUpdateInstallFile
            pendingUpdateInstallFile = null
            if (file != null && file.exists()) {
                if (canRequestPackageInstalls()) {
                    installApk(file)
                } else {
                    Toast.makeText(this, R.string.updater_install_permission_denied, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onDestroy() {
        unregisterUpdateReceiver()
        updateProgressDialog?.dismiss()
        updateProgressDialog = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------------
    // In-App-Updater: GitHub-Release prüfen, versioniert vergleichen, APK laden und installieren
    // ---------------------------------------------------------------------------------------------

    private fun checkForUpdates(interactive: Boolean) {
        if (updateCheckRunning) {
            if (interactive) Toast.makeText(this, R.string.updater_search_running, Toast.LENGTH_SHORT).show()
            return
        }
        updateCheckRunning = true

        // Fortschrittsdialog nur bei manueller Suche; er verhindert außerdem Doppel-Taps.
        var progressDialog: AlertDialog? = null
        if (interactive) {
            val dialogView = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(24), dp(20), dp(24), dp(20))
            }
            val progress = android.widget.ProgressBar(this).apply {
                isIndeterminate = true
                layoutParams = android.widget.LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                    marginEnd = dp(16)
                }
            }
            val label = TextView(this).apply {
                text = getString(R.string.updater_checking)
                textSize = 16f
            }
            dialogView.addView(progress)
            dialogView.addView(label)
            progressDialog = AlertDialog.Builder(this)
                .setTitle(R.string.menu_check_updates)
                .setView(dialogView)
                .setCancelable(false)
                .create()
            progressDialog.show()
            updateProgressDialog = progressDialog
        }

        lifecycleScope.launch {
            val result: Result<UpdateRelease> = withContext(Dispatchers.IO) {
                runCatching { fetchLatestRelease() }
            }
            if (progressDialog?.isShowing == true) progressDialog.dismiss()
            if (updateProgressDialog === progressDialog) updateProgressDialog = null
            updateCheckRunning = false
            if (isFinishing || isDestroyed) return@launch

            val currentVersion = try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
            } catch (_: Exception) {
                "0"
            }
            val currentParsed = parseVersion(currentVersion)

            result.fold(
                onSuccess = { release ->
                    if (currentParsed == null) {
                        showUpdaterError(getString(R.string.updater_error_invalid))
                        return@fold
                    }
                    val comparison = compareVersions(release.version, currentParsed)
                    when {
                        comparison > 0 -> showUpdateAvailableDialog(release, currentVersion)
                        comparison < 0 -> showUpToDateDialog(
                            titleRes = R.string.updater_newer_installed_title,
                            message = getString(
                                R.string.updater_newer_installed_msg,
                                currentVersion,
                                release.tag.removePrefix("v").removePrefix("V")
                            )
                        )
                        else -> showUpToDateDialog(
                            titleRes = R.string.updater_up_to_date_title,
                            message = getString(
                                R.string.updater_up_to_date_msg,
                                currentVersion,
                                release.tag.removePrefix("v").removePrefix("V")
                            )
                        )
                    }
                },
                onFailure = { error ->
                    Log.e(TAG, "Update check failed", error)
                    val message = when (error) {
                        is UpdateHttpException -> {
                            if (error.statusCode == 403 || error.statusCode == 429) {
                                getString(R.string.updater_error_rate_limit)
                            } else {
                                getString(R.string.updater_error_http, error.statusCode)
                            }
                        }
                        is java.net.SocketTimeoutException,
                        is java.net.UnknownHostException,
                        is java.io.IOException -> getString(R.string.updater_error_network)
                        else -> getString(R.string.updater_error_invalid)
                    }
                    showUpdaterError(message)
                }
            )
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun showUpdaterError(message: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.updater_error_title)
            .setMessage(message)
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    private fun showUpToDateDialog(titleRes: Int, message: String) {
        AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setMessage(message)
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    private fun showUpdateAvailableDialog(release: UpdateRelease, currentVersion: String) {
        val sizeText = Formatter.formatShortFileSize(this, release.sizeBytes)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.updater_available_title, release.tag.removePrefix("v").removePrefix("V")))
            .setMessage(
                getString(
                    R.string.updater_available_msg,
                    currentVersion,
                    release.tag.removePrefix("v").removePrefix("V"),
                    release.assetName,
                    sizeText
                )
            )
            .setPositiveButton(R.string.updater_download) { _, _ ->
                downloadAndInstallApk(release)
            }
            .setNegativeButton(R.string.updater_later, null)
            .show()
    }

    /** Lädt die neueste veröffentlichte GitHub-Release (keine Drafts/Prereleases) und wählt die APK. */
    private fun fetchLatestRelease(): UpdateRelease {
        val connection = URL(UPDATE_API_URL).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "ExifScrubberSpoofer-App")
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code != HttpURLConnection.HTTP_OK) throw UpdateHttpException(code)

            val json = JSONObject(body)
            if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) {
                throw java.io.IOException("Latest release is not stable")
            }
            val tag = json.optString("tag_name").trim()
            val version = parseVersion(tag) ?: throw java.io.IOException("Invalid release tag")
            val assets: JSONArray = json.optJSONArray("assets") ?: JSONArray()
            data class ApkCandidate(val name: String, val url: String, val size: Long, val score: Int)
            var best: ApkCandidate? = null
            val versionCore = version.joinToString(".")
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name").trim()
                val url = asset.optString("browser_download_url").trim()
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                if (!url.startsWith("https://", ignoreCase = true)) continue
                val lower = name.lowercase()
                var score = 0
                if (lower.contains(versionCore)) score += 4
                if (lower.contains("exifscrubber") || lower.contains("exif")) score += 2
                if (asset.optString("state", "uploaded") == "uploaded") score += 1
                val candidate = ApkCandidate(name, url, asset.optLong("size", 0L), score)
                if (best == null || candidate.score > best!!.score) best = candidate
            }
            val apk = best ?: throw java.io.IOException("Release has no APK asset")
            if (apk.size <= 0L) throw java.io.IOException("APK asset has invalid size")
            return UpdateRelease(tag, version, apk.name, apk.url, apk.size)
        } finally {
            connection.disconnect()
        }
    }

    private fun parseVersion(raw: String): List<Int>? {
        val match = Regex("^[vV]?(\\d+(?:\\.\\d+)*)").find(raw.trim()) ?: return null
        val parts = match.groupValues[1].split('.')
        val values = ArrayList<Int>(parts.size)
        for (part in parts) values.add(part.toIntOrNull() ?: return null)
        return values
    }

    private fun compareVersions(a: List<Int>, b: List<Int>): Int {
        val length = maxOf(a.size, b.size)
        for (i in 0 until length) {
            val left = a.getOrElse(i) { 0 }
            val right = b.getOrElse(i) { 0 }
            if (left != right) return left.compareTo(right)
        }
        return 0
    }

    private fun downloadAndInstallApk(release: UpdateRelease) {
        unregisterUpdateReceiver()
        val destination = try {
            val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: throw java.io.IOException("External files directory unavailable")
            if (!dir.exists() && !dir.mkdirs()) throw java.io.IOException("Cannot create downloads directory")
            File(dir, UPDATE_APK_NAME)
        } catch (e: Exception) {
            Log.e(TAG, "Download directory failed", e)
            Toast.makeText(this, R.string.updater_download_failed, Toast.LENGTH_LONG).show()
            return
        }
        if (destination.exists()) destination.delete()

        val request = DownloadManager.Request(Uri.parse(release.downloadUrl))
            .setTitle(getString(R.string.updater_download_title))
            .setDescription(getString(R.string.updater_download_description, release.tag))
            .setMimeType(APK_MIME)
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(false)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, UPDATE_APK_NAME)

        val manager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        val downloadId = try {
            manager.enqueue(request)
        } catch (e: Exception) {
            Log.e(TAG, "Download enqueue failed", e)
            Toast.makeText(this, R.string.updater_download_failed, Toast.LENGTH_LONG).show()
            return
        }
        activeUpdateDownloadId = downloadId
        Toast.makeText(this, R.string.updater_download_started, Toast.LENGTH_SHORT).show()

        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                if (id != activeUpdateDownloadId) return
                unregisterUpdateReceiver()
                val status = queryDownloadStatus(manager, id)
                if (status == DownloadManager.STATUS_SUCCESSFUL && destination.exists() && destination.length() > 0L) {
                    installApk(destination)
                } else if (status == DownloadManager.STATUS_FAILED) {
                    Log.e(TAG, "Update download failed with status $status")
                    Toast.makeText(this@MainActivity, R.string.updater_download_failed, Toast.LENGTH_LONG).show()
                } else if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    Toast.makeText(this@MainActivity, R.string.updater_download_verify_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
        updateDownloadReceiver = receiver
        try {
            ContextCompat.registerReceiver(
                this@MainActivity,
                receiver,
                android.content.IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (e: Exception) {
            Log.e(TAG, "Download receiver registration failed", e)
            updateDownloadReceiver = null
            // Der Download läuft weiter; ein erneuter Check kann ihn abschließen.
        }
    }

    private fun unregisterUpdateReceiver() {
        val receiver = updateDownloadReceiver ?: return
        updateDownloadReceiver = null
        try {
            unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
    }

    private fun queryDownloadStatus(manager: DownloadManager, id: Long): Int {
        val query = DownloadManager.Query().setFilterById(id)
        try {
            manager.query(query)?.use { cursor: Cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                    if (index >= 0) return cursor.getInt(index)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Download status query failed", e)
        }
        return -1
    }

    private fun canRequestPackageInstalls(): Boolean =
        packageManager.canRequestPackageInstalls()

    private fun installApk(file: File) {
        if (!file.exists() || file.length() <= 0L) {
            Toast.makeText(this, R.string.updater_download_verify_failed, Toast.LENGTH_LONG).show()
            return
        }
        if (!canRequestPackageInstalls()) {
            pendingUpdateInstallFile = file
            AlertDialog.Builder(this)
                .setTitle(R.string.updater_install_permission_title)
                .setMessage(R.string.updater_install_permission_msg)
                .setPositiveButton(R.string.updater_install_permission_open) { _, _ ->
                    awaitingInstallPermission = true
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (e: Exception) {
                        awaitingInstallPermission = false
                        Log.e(TAG, "Unknown-sources settings unavailable", e)
                        Toast.makeText(this, R.string.updater_install_permission_denied, Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    pendingUpdateInstallFile = null
                }
                .show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Installation intent failed", e)
            Toast.makeText(this, R.string.updater_install_failed, Toast.LENGTH_LONG).show()
        }
    }
}

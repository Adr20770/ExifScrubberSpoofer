package com.ADR20770.exifscrubberspoofer

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Einmalige Einrichtung des verschlüsselten Tresors:
 * Schritt 1 erklärt die Sicherheitsfunktionen, Schritt 2 legt das Tresor-Passwort fest,
 * Schritt 3 erlaubt optional die Schnellentsperrung per Fingerabdruck / Geräte-PIN.
 */
class VaultSetupActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "VaultSetupActivity"
        private const val KEY_STEP = "vault_setup_step"
        private const val KEY_QUICK_TOUCHED = "vault_setup_quick_touched"
    }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var stepIntro: View
    private lateinit var stepPass: View
    private lateinit var stepQuick: View
    private lateinit var dots: List<View>
    private lateinit var passLayout: TextInputLayout
    private lateinit var passInput: TextInputEditText
    private lateinit var confirmLayout: TextInputLayout
    private lateinit var confirmInput: TextInputEditText
    private lateinit var passError: android.widget.TextView
    private lateinit var strengthBars: List<View>
    private lateinit var strengthLabel: android.widget.TextView
    private lateinit var switchQuick: SwitchMaterial
    private lateinit var quickUnavailable: View
    private lateinit var btnOpenSecurity: MaterialButton
    private lateinit var btnCreate: MaterialButton
    private lateinit var createProgress: ProgressBar

    private var currentStep = 0
    private var quickTouched = false
    private var updatingSwitch = false
    private var creating = false

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Release-Builds erzwingen FLAG_SECURE immer; Debug-Builds erlauben Test-Screenshots.
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        }
        setContentView(R.layout.activity_vault_setup)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.vaultSetupRoot)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        toolbar = findViewById(R.id.vaultSetupToolbar)
        stepIntro = findViewById(R.id.setupStepIntro)
        stepPass = findViewById(R.id.setupStepPass)
        stepQuick = findViewById(R.id.setupStepQuick)
        dots = listOf(
            findViewById(R.id.setupDot1),
            findViewById(R.id.setupDot2),
            findViewById(R.id.setupDot3)
        )
        passLayout = findViewById(R.id.setupPassLayout)
        passInput = findViewById(R.id.setupPassInput)
        confirmLayout = findViewById(R.id.setupConfirmLayout)
        confirmInput = findViewById(R.id.setupConfirmInput)
        passError = findViewById(R.id.setupPassError)
        strengthBars = listOf(
            findViewById(R.id.setupStrengthBar1),
            findViewById(R.id.setupStrengthBar2),
            findViewById(R.id.setupStrengthBar3)
        )
        strengthLabel = findViewById(R.id.setupStrengthLabel)
        switchQuick = findViewById(R.id.switchQuickUnlock)
        quickUnavailable = findViewById(R.id.setupQuickUnavailable)
        btnOpenSecurity = findViewById(R.id.btnSetupOpenSecurity)
        btnCreate = findViewById(R.id.btnSetupCreate)
        createProgress = findViewById(R.id.setupCreateProgress)

        toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (creating) return
                if (currentStep > 0) showStep(currentStep - 1) else finish()
            }
        })

        findViewById<MaterialButton>(R.id.btnSetupStart).setOnClickListener { showStep(1) }
        findViewById<MaterialButton>(R.id.btnSetupBackPass).setOnClickListener { showStep(0) }
        findViewById<MaterialButton>(R.id.btnSetupNextPass).setOnClickListener {
            hideKeyboard()
            if (validatePassphrase(showErrors = true)) showStep(2)
        }
        findViewById<MaterialButton>(R.id.btnSetupBackQuick).setOnClickListener { showStep(1) }
        btnCreate.setOnClickListener { createVault() }
        btnOpenSecurity.setOnClickListener {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS))
            } catch (_: Exception) {
            }
        }

        passInput.doAfterTextChanged {
            passLayout.error = null
            passError.visibility = View.GONE
            updateStrength()
        }
        confirmInput.doAfterTextChanged { confirmLayout.error = null }
        confirmInput.setOnEditorActionListener { _, _, _ ->
            hideKeyboard()
            if (validatePassphrase(showErrors = true)) showStep(2)
            true
        }

        switchQuick.setOnCheckedChangeListener { _, _ ->
            if (!updatingSwitch) quickTouched = true
        }

        currentStep = (savedInstanceState?.getInt(KEY_STEP, 0) ?: 0).coerceIn(0, 2)
        quickTouched = savedInstanceState?.getBoolean(KEY_QUICK_TOUCHED, false) ?: false
        showStep(currentStep)
    }

    override fun onResume() {
        super.onResume()
        if (::switchQuick.isInitialized) updateQuickUnlockUi()
        if (::strengthLabel.isInitialized) updateStrength()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_STEP, currentStep)
        outState.putBoolean(KEY_QUICK_TOUCHED, quickTouched)
    }

    private fun showStep(step: Int) {
        currentStep = step.coerceIn(0, 2)
        stepIntro.visibility = if (currentStep == 0) View.VISIBLE else View.GONE
        stepPass.visibility = if (currentStep == 1) View.VISIBLE else View.GONE
        stepQuick.visibility = if (currentStep == 2) View.VISIBLE else View.GONE
        updateDots()
        if (currentStep == 1) updateStrength()
        if (currentStep == 2) updateQuickUnlockUi()
    }

    private fun updateDots() {
        val root = findViewById<View>(R.id.vaultSetupRoot)
        val activeColor = MaterialColors.getColor(root, com.google.android.material.R.attr.colorPrimary)
        val inactiveColor = androidx.core.graphics.ColorUtils.setAlphaComponent(
            MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant),
            80
        )
        dots.forEachIndexed { index, dot ->
            ViewCompat.setBackgroundTintList(
                dot,
                ColorStateList.valueOf(if (index == currentStep) activeColor else inactiveColor)
            )
        }
    }

    private fun updateQuickUnlockUi() {
        val secure = VaultManager.isDeviceSecure(this)
        updatingSwitch = true
        switchQuick.isEnabled = secure && !creating
        if (!secure) {
            switchQuick.isChecked = false
            quickUnavailable.visibility = View.VISIBLE
            btnOpenSecurity.visibility = View.VISIBLE
        } else {
            if (!quickTouched) switchQuick.isChecked = true
            quickUnavailable.visibility = View.GONE
            btnOpenSecurity.visibility = View.GONE
        }
        updatingSwitch = false
    }

    private fun updateStrength() {
        val pass = passInput.text?.toString().orEmpty()
        val score: Int
        val labelRes: Int
        if (pass.isEmpty()) {
            score = 0
            labelRes = 0
        } else if (pass.length < 8) {
            score = 1
            labelRes = R.string.vault_strength_short
        } else {
            var s = 1
            if (pass.length >= 12) s++
            var classes = 0
            if (pass.any { it.isLowerCase() }) classes++
            if (pass.any { it.isUpperCase() }) classes++
            if (pass.any { it.isDigit() }) classes++
            if (pass.any { !it.isLetterOrDigit() }) classes++
            if (classes >= 3) s++ else if (classes >= 2 && pass.length >= 12) s++
            score = s.coerceAtMost(3)
            labelRes = when (score) {
                1 -> R.string.vault_strength_weak
                2 -> R.string.vault_strength_medium
                else -> R.string.vault_strength_strong
            }
        }
        val root = findViewById<View>(R.id.vaultSetupRoot)
        val inactive = MaterialColors.getColor(root, com.google.android.material.R.attr.colorOutlineVariant)
        val active = when (score) {
            1 -> Color.parseColor("#D32F2F")
            2 -> Color.parseColor("#F57C00")
            3 -> Color.parseColor("#2E7D32")
            else -> inactive
        }
        strengthBars.forEachIndexed { index, bar ->
            ViewCompat.setBackgroundTintList(
                bar,
                ColorStateList.valueOf(if (index < score) active else inactive)
            )
        }
        strengthLabel.text = if (labelRes == 0) "" else getString(labelRes)
    }

    private fun validatePassphrase(showErrors: Boolean): Boolean {
        val pass = passInput.text?.toString().orEmpty()
        val confirm = confirmInput.text?.toString().orEmpty()
        passLayout.error = null
        confirmLayout.error = null
        passError.visibility = View.GONE

        if (pass.length < 8) {
            if (showErrors) passLayout.error = getString(R.string.vault_pass_too_short)
            return false
        }
        if (isTrivialPassword(pass)) {
            if (showErrors) {
                passLayout.error = getString(R.string.vault_pass_too_weak)
                passError.text = getString(R.string.vault_pass_too_weak)
                passError.visibility = View.VISIBLE
            }
            return false
        }
        if (pass != confirm) {
            if (showErrors) confirmLayout.error = getString(R.string.vault_pass_mismatch)
            return false
        }
        return true
    }

    private fun isTrivialPassword(pass: String): Boolean {
        val lower = pass.lowercase()
        val common = setOf(
            "password", "passwort", "12345678", "123456789", "qwertyui", "11111111",
            "00000000", "iloveyou", "abcd1234", "password1", "passwort1"
        )
        return lower in common || pass.toSet().size <= 2
    }

    private fun setCreateBusy(busy: Boolean) {
        btnCreate.isEnabled = !busy
        btnCreate.text = getString(if (busy) R.string.vault_setup_creating else R.string.vault_setup_create)
        btnCreate.textSize = if (busy) 12f else 14f
        findViewById<MaterialButton>(R.id.btnSetupBackQuick).isEnabled = !busy
        switchQuick.isEnabled = !busy && VaultManager.isDeviceSecure(this)
        createProgress.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun createVault() {
        if (creating) return
        hideKeyboard()
        if (!validatePassphrase(showErrors = true)) {
            showStep(1)
            validatePassphrase(showErrors = true)
            return
        }
        val pass = passInput.text?.toString().orEmpty()
        val useQuick = switchQuick.isChecked && VaultManager.isDeviceSecure(this)
        creating = true
        setCreateBusy(true)

        lifecycleScope.launch {
            val result: Result<Boolean> = withContext(Dispatchers.IO) {
                try {
                    if (!VaultManager.createVault(applicationContext, pass)) {
                        throw IllegalStateException("createVault returned false")
                    }
                    val quickOk = if (useQuick) VaultManager.enableQuickUnlock(applicationContext) else true
                    Result.success(quickOk)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            creating = false
            if (isFinishing || isDestroyed) return@launch
            setCreateBusy(false)
            if (result.isSuccess) {
                if (useQuick && result.getOrNull() == false) {
                    Toast.makeText(this@VaultSetupActivity, R.string.vault_quick_enable_failed, Toast.LENGTH_LONG).show()
                }
                val importUri = intent.getStringExtra(VaultManager.EXTRA_IMPORT_URI)
                val vaultIntent = Intent(this@VaultSetupActivity, VaultActivity::class.java)
                if (importUri != null) vaultIntent.putExtra(VaultManager.EXTRA_IMPORT_URI, importUri)
                startActivity(vaultIntent)
                finish()
            } else {
                Log.e(TAG, "Vault creation failed", result.exceptionOrNull())
                Toast.makeText(this@VaultSetupActivity, R.string.toast_vault_error, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun hideKeyboard() {
        try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.hideSoftInputFromWindow(passInput.windowToken, 0)
        } catch (_: Exception) {
        }
    }
}

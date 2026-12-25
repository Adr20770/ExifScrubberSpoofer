package com.ADR20770.exifscrubberspoofer

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

data class OnboardingSlide(
    val iconRes: Int,
    val titleRes: Int,
    val descRes: Int,
    val isThemeSlide: Boolean = false
)

class OnboardingActivity : AppCompatActivity() {

    private lateinit var viewPager: ViewPager2
    private lateinit var btnNextSlide: MaterialButton
    private lateinit var btnSkip: MaterialButton
    private lateinit var privacyNotice: View
    private lateinit var adapter: OnboardingAdapter
    private lateinit var dots: List<View>
    private lateinit var slides: List<OnboardingSlide>

    companion object {
        private const val KEY_PAGE = "onboarding_page"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_onboarding)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.onboardingRoot)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        slides = listOf(
            OnboardingSlide(
                R.drawable.ic_onboarding_metadata,
                R.string.onboarding_title_1,
                R.string.onboarding_desc_1
            ),
            OnboardingSlide(
                R.drawable.ic_onboarding_spoof,
                R.string.onboarding_title_2,
                R.string.onboarding_desc_2
            ),
            OnboardingSlide(
                R.drawable.ic_onboarding_privacy,
                R.string.onboarding_title_3,
                R.string.onboarding_desc_3
            ),
            OnboardingSlide(
                R.drawable.ic_onboarding_vault,
                R.string.onboarding_title_vault,
                R.string.onboarding_desc_vault
            ),
            OnboardingSlide(
                R.drawable.ic_onboarding_theme,
                R.string.onboarding_title_4,
                R.string.onboarding_desc_4,
                isThemeSlide = true
            )
        )

        viewPager = findViewById(R.id.viewPager)
        btnNextSlide = findViewById(R.id.btnNextSlide)
        btnSkip = findViewById(R.id.btnSkip)
        privacyNotice = findViewById(R.id.privacyNotice)
        dots = listOf(
            findViewById(R.id.dot1),
            findViewById(R.id.dot2),
            findViewById(R.id.dot3),
            findViewById(R.id.dot4),
            findViewById(R.id.dot5)
        )

        adapter = OnboardingAdapter(
            slides = slides,
            initialTheme = ThemeHelper.getThemeChoice(this),
            onThemeSelected = { choice -> onThemeSelected(choice) }
        )
        viewPager.adapter = adapter

        viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                updatePageUi(position)
            }
        })

        val initialPage = (savedInstanceState?.getInt(KEY_PAGE, 0) ?: 0)
            .coerceIn(0, slides.lastIndex)
        viewPager.setCurrentItem(initialPage, false)
        updatePageUi(initialPage)

        btnNextSlide.setOnClickListener {
            if (viewPager.currentItem < slides.lastIndex) {
                viewPager.currentItem = viewPager.currentItem + 1
            } else {
                completeOnboarding()
            }
        }

        btnSkip.setOnClickListener { completeOnboarding() }

        findViewById<View>(R.id.btnPrivacyPolicy).setOnClickListener {
            showPrivacyPolicyDialog()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::viewPager.isInitialized) {
            outState.putInt(KEY_PAGE, viewPager.currentItem)
        }
    }

    private fun updatePageUi(position: Int) {
        val isLast = position == slides.lastIndex
        btnNextSlide.text = getString(if (isLast) R.string.btn_start_app else R.string.btn_next_slide)
        btnSkip.visibility = if (isLast) View.INVISIBLE else View.VISIBLE
        privacyNotice.visibility = if (isLast) View.VISIBLE else View.GONE
        updateDots(position)
    }

    private fun updateDots(position: Int) {
        val root = findViewById<View>(R.id.onboardingRoot)
        val activeColor = MaterialColors.getColor(root, com.google.android.material.R.attr.colorPrimary)
        val inactiveColor = ColorUtils.setAlphaComponent(
            MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant),
            80
        )
        dots.forEachIndexed { index, dot ->
            ViewCompat.setBackgroundTintList(
                dot,
                ColorStateList.valueOf(if (index == position) activeColor else inactiveColor)
            )
        }
    }

    private fun onThemeSelected(choice: Int) {
        val prefs = getSharedPreferences(ThemeHelper.PREFS_NAME, MODE_PRIVATE)
        val oldChoice = prefs.getInt(ThemeHelper.KEY_THEME_CHOICE, ThemeHelper.THEME_SYSTEM)
        adapter.setSelectedTheme(choice)
        if (oldChoice == choice) return

        prefs.edit().putInt(ThemeHelper.KEY_THEME_CHOICE, choice).apply()

        val newMode = ThemeHelper.nightModeFor(choice)
        val desiredNight = ThemeHelper.isNightTheme(choice, this)
        val currentNight =
            (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val oledChanged = (oldChoice == ThemeHelper.THEME_OLED) != (choice == ThemeHelper.THEME_OLED)

        AppCompatDelegate.setDefaultNightMode(newMode)
        if (desiredNight == currentNight && oledChanged) {
            // Gleiche Tag/Nacht-Konfiguration, aber anderes Theme-Ressourcen-Set (OLED <-> Standard).
            recreate()
        }
    }

    private fun completeOnboarding() {
        getSharedPreferences("app_prefs", MODE_PRIVATE).edit()
            .putBoolean("app_language_set", true)
            .putBoolean("pref_onboarding_completed", true)
            .putBoolean("gdpr_consent_given", true)
            .putBoolean("is_first_run", false)
            .apply()
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun showPrivacyPolicyDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.privacy_policy_title)
            .setMessage(getText(R.string.privacy_policy_message))
            .setPositiveButton(R.string.ok, null)
            .show()
    }
}

class OnboardingAdapter(
    private val slides: List<OnboardingSlide>,
    initialTheme: Int,
    private val onThemeSelected: (Int) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var selectedTheme: Int = initialTheme

    fun setSelectedTheme(choice: Int) {
        if (selectedTheme == choice) return
        selectedTheme = choice
        notifyItemChanged(slides.size - 1)
    }

    override fun getItemViewType(position: Int): Int =
        if (slides[position].isThemeSlide) VIEW_TYPE_THEME else VIEW_TYPE_STANDARD

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_THEME) {
            ThemeHolder(inflater.inflate(R.layout.item_onboarding_theme, parent, false))
        } else {
            StandardHolder(inflater.inflate(R.layout.item_onboarding_slide, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val slide = slides[position]
        when (holder) {
            is StandardHolder -> {
                holder.icon.setImageResource(slide.iconRes)
                holder.title.setText(slide.titleRes)
                holder.desc.setText(slide.descRes)
            }
            is ThemeHolder -> {
                holder.title.setText(slide.titleRes)
                holder.desc.setText(slide.descRes)
                holder.bindSelected(selectedTheme)
                val listener = View.OnClickListener { v ->
                    val choice = when (v.id) {
                        R.id.themeOptionSystem -> ThemeHelper.THEME_SYSTEM
                        R.id.themeOptionLight -> ThemeHelper.THEME_LIGHT
                        R.id.themeOptionDark -> ThemeHelper.THEME_DARK
                        R.id.themeOptionOled -> ThemeHelper.THEME_OLED
                        else -> return@OnClickListener
                    }
                    onThemeSelected(choice)
                }
                holder.optionSystem.setOnClickListener(listener)
                holder.optionLight.setOnClickListener(listener)
                holder.optionDark.setOnClickListener(listener)
                holder.optionOled.setOnClickListener(listener)
            }
        }
    }

    override fun getItemCount(): Int = slides.size

    class StandardHolder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.slideIcon)
        val title: TextView = view.findViewById(R.id.slideTitle)
        val desc: TextView = view.findViewById(R.id.slideDescription)
    }

    class ThemeHolder(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.themeSlideTitle)
        val desc: TextView = view.findViewById(R.id.themeSlideDescription)
        val optionSystem: MaterialCardView = view.findViewById(R.id.themeOptionSystem)
        val optionLight: MaterialCardView = view.findViewById(R.id.themeOptionLight)
        val optionDark: MaterialCardView = view.findViewById(R.id.themeOptionDark)
        val optionOled: MaterialCardView = view.findViewById(R.id.themeOptionOled)

        fun bindSelected(selected: Int) {
            val primary = MaterialColors.getColor(optionSystem, com.google.android.material.R.attr.colorPrimary)
            val outline = MaterialColors.getColor(optionSystem, com.google.android.material.R.attr.colorOutlineVariant)
            val density = optionSystem.resources.displayMetrics.density
            val cards = listOf(
                ThemeHelper.THEME_SYSTEM to optionSystem,
                ThemeHelper.THEME_LIGHT to optionLight,
                ThemeHelper.THEME_DARK to optionDark,
                ThemeHelper.THEME_OLED to optionOled
            )
            cards.forEach { (choice, card) ->
                val isSelected = choice == selected
                card.strokeColor = if (isSelected) primary else outline
                card.strokeWidth = ((if (isSelected) 2.5f else 1f) * density).toInt()
                card.cardElevation = if (isSelected) 3f * density else 0f
                card.isSelected = isSelected
            }
        }
    }

    companion object {
        private const val VIEW_TYPE_STANDARD = 0
        private const val VIEW_TYPE_THEME = 1
    }
}

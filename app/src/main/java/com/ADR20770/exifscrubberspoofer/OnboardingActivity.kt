package com.ADR20770.exifscrubberspoofer

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.button.MaterialButton

data class OnboardingSlide(
    val iconRes: Int,
    val titleRes: Int,
    val descRes: Int
)

class OnboardingActivity : AppCompatActivity() {

    private lateinit var viewPager: ViewPager2
    private lateinit var btnNextSlide: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_onboarding)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.onboardingRoot)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        val slides = listOf(
            OnboardingSlide(android.R.drawable.ic_dialog_map, R.string.onboarding_title_1, R.string.onboarding_desc_1),
            OnboardingSlide(android.R.drawable.ic_secure, R.string.onboarding_title_2, R.string.onboarding_desc_2),
            OnboardingSlide(android.R.drawable.checkbox_on_background, R.string.onboarding_title_3, R.string.onboarding_desc_3)
        )

        viewPager = findViewById(R.id.viewPager)
        btnNextSlide = findViewById(R.id.btnNextSlide)

        val isBetaDesign = getSharedPreferences("app_prefs", MODE_PRIVATE)
            .getBoolean("pref_beta_metallic_design", false)
        if (isBetaDesign) {
            btnNextSlide.background = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.btn_metallic_blue)
            btnNextSlide.backgroundTintList = null
        }

        val adapter = OnboardingAdapter(slides)
        viewPager.adapter = adapter

        viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (position == slides.size - 1) {
                    btnNextSlide.text = getString(R.string.btn_start_app)
                } else {
                    btnNextSlide.text = getString(R.string.btn_next_slide)
                }
            }
        })

        btnNextSlide.setOnClickListener {
            if (viewPager.currentItem < slides.size - 1) {
                viewPager.currentItem = viewPager.currentItem + 1
            } else {
                getSharedPreferences("app_prefs", MODE_PRIVATE).edit()
                    .putBoolean("pref_onboarding_completed", true)
                    .apply()
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }
        }
    }
}

class OnboardingAdapter(private val slides: List<OnboardingSlide>) :
    RecyclerView.Adapter<OnboardingAdapter.ViewHolder>() {

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.slideIcon)
        val title: TextView = view.findViewById(R.id.slideTitle)
        val desc: TextView = view.findViewById(R.id.slideDescription)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_onboarding_slide, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val slide = slides[position]
        holder.icon.setImageResource(slide.iconRes)
        holder.title.setText(slide.titleRes)
        holder.desc.setText(slide.descRes)
    }

    override fun getItemCount() = slides.size
}

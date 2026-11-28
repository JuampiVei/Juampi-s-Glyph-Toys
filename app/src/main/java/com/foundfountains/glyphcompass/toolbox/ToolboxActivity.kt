package com.foundfountains.glyphcompass.toolbox

import android.Manifest
import android.app.StatusBarManager
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.foundfountains.glyphcompass.R
import com.foundfountains.glyphcompass.fountain.fountainModule
import com.foundfountains.glyphcompass.pitwall.PitRuntime
import com.foundfountains.glyphcompass.pitwall.pitModule
import com.foundfountains.glyphcompass.tuner.hasTunerMic
import com.foundfountains.glyphcompass.tuner.prepareTuner
import com.foundfountains.glyphcompass.tuner.tunerModule
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import kotlin.math.roundToInt

private val modules = listOf(fountainModule, pitModule, tunerModule)

class ToolboxActivity : AppCompatActivity() {
    private val settings by lazy { ModuleSettings(this) }
    private val tunerMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && hasWindowFocus()) prepareTuner(this)
    }
    private val density get() = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.nothing_dark_bg))
            addView(content, MATCH_PARENT, WRAP_CONTENT)
        }
        setContentView(scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        content.addView(TextView(this).apply {
            text = getString(R.string.toolbox_title)
            textSize = 26f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.08f
            setTextColor(getColor(R.color.white))
        })
        content.addView(TextView(this).apply {
            text = getString(R.string.toolbox_subtitle)
            setTextColor(getColor(R.color.nothing_text_secondary))
            setPadding(0, dp(8), 0, dp(24))
        })
        modules.forEach { module -> addModule(content, module) }
    }

    private fun addModule(content: LinearLayout, module: ToolboxModule) {
        val title = getString(module.name)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.nothing_card_bg))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        content.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })
        val open = MaterialButton(this).apply {
            text = getString(R.string.module_open, title)
            setOnClickListener { startActivity(module.openIntent(this@ToolboxActivity)) }
        }
        val addTile = module.tileComponent(this)?.let { component ->
            MaterialButton(this).apply {
                text = getString(R.string.module_add_tile, getString(module.tileLabel))
                setOnClickListener {
                    getSystemService(StatusBarManager::class.java)?.requestAddTileService(
                        component, getString(module.tileLabel),
                        Icon.createWithResource(this@ToolboxActivity, module.icon), mainExecutor
                    ) { /* System UI owns the confirmation. */ }
                }
            }
        }
        val enabled = settings.isEnabled(module)
        open.isEnabled = enabled
        addTile?.isEnabled = enabled
        card.addView(MaterialSwitch(this).apply {
            text = getString(R.string.module_enable, title)
            setTextColor(getColor(R.color.white))
            isChecked = enabled
            setOnCheckedChangeListener { _, checked ->
                settings.setEnabled(module, checked)
                if (module == pitModule) {
                    val runtime = PitRuntime.get(this@ToolboxActivity)
                    if (checked) runtime.moduleEnabled() else runtime.disableModule()
                }
                if (module == tunerModule && checked) {
                    if (hasTunerMic(this@ToolboxActivity)) prepareTuner(this@ToolboxActivity)
                    else tunerMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                }
                open.isEnabled = checked
                addTile?.isEnabled = checked
            }
        }, MATCH_PARENT, WRAP_CONTENT)
        card.addView(TextView(this).apply {
            setText(module.description)
            setTextColor(getColor(R.color.nothing_text_secondary))
            setPadding(0, dp(8), 0, dp(8))
        })
        card.addView(open, MATCH_PARENT, WRAP_CONTENT)
        addTile?.let { card.addView(it, MATCH_PARENT, WRAP_CONTENT) }
    }

    override fun onResume() {
        super.onResume()
        modules.forEach(settings::syncShortcut)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) prepareTuner(this)
    }
}

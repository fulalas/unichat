package org.unichat.app

import android.os.Bundle
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.SwitchCompat

class SettingsActivity : BaseActivity() {

    private val nightModes = intArrayOf(
        AppCompatDelegate.MODE_NIGHT_NO,
        AppCompatDelegate.MODE_NIGHT_YES,
        AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
    )
    private val nightLabels = intArrayOf(R.string.theme_light, R.string.theme_dark, R.string.theme_system)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        supportActionBar?.apply {
            setTitle(R.string.settings)
            setDisplayHomeAsUpEnabled(true)
        }

        val theme = nightModes.indexOf(Prefs.nightMode(this)).coerceAtLeast(0)
        findViewById<TextView>(R.id.valueTheme).setText(nightLabels[theme])
        findViewById<android.view.View>(R.id.rowTheme).setOnClickListener { showThemeDialog() }
        findViewById<TextView>(R.id.valueFont).text = "%.2f".format(Prefs.fontScale(this))
        findViewById<android.view.View>(R.id.rowFont).setOnClickListener { showFontSizeDialog() }

        bind(R.id.switchAutoplayVoice, Prefs.AUTOPLAY_VOICE)
        val sender = bind(R.id.switchNotifySender, Prefs.NOTIFY_SHOW_SENDER) { Notifications.reset(this) }
        val preview = bind(R.id.switchNotifyPreview, Prefs.NOTIFY_SHOW_PREVIEW) { Notifications.reset(this) }
        val notify = bind(R.id.switchNotify, Prefs.NOTIFY_MESSAGES) { on ->
            sender.isEnabled = on
            preview.isEnabled = on
            if (!on) Notifications.reset(this)
        }
        sender.isEnabled = notify.isChecked
        preview.isEnabled = notify.isChecked
    }

    private fun bind(id: Int, key: String, onChange: (Boolean) -> Unit = {}): SwitchCompat =
        findViewById<SwitchCompat>(id).apply {
            isChecked = Prefs.flag(this@SettingsActivity, key)
            setOnCheckedChangeListener { _, on ->
                Prefs.setFlag(this@SettingsActivity, key, on)
                onChange(on)
            }
        }

    private fun showThemeDialog() {
        val current = nightModes.indexOf(Prefs.nightMode(this)).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.theme)
            .setSingleChoiceItems(nightLabels.map { getString(it) }.toTypedArray(), current) { dialog, which ->
                Prefs.setNightMode(this, nightModes[which])
                AppCompatDelegate.setDefaultNightMode(nightModes[which])
                findViewById<TextView>(R.id.valueTheme).setText(nightLabels[which])
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showFontSizeDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_font_size, null)
        val seek = view.findViewById<SeekBar>(R.id.fontSeek)
        val preview = view.findViewById<TextView>(R.id.fontPreview)
        fun scaleFor(progress: Int) = Prefs.FONT_MIN + progress * 0.1f
        fun progressFor(scale: Float) = Math.round((scale - Prefs.FONT_MIN) / 0.1f)
        val baseSp = 17f
        val currentScale = Prefs.fontScale(this)
        seek.progress = progressFor(currentScale).coerceIn(0, seek.max)
        preview.textSize = baseSp * scaleFor(seek.progress) / currentScale
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                preview.textSize = baseSp * scaleFor(p) / currentScale
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        AlertDialog.Builder(this)
            .setTitle(R.string.font_size)
            .setView(view)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val newScale = scaleFor(seek.progress)
                if (newScale != currentScale) {
                    Prefs.setFontScale(this, newScale)
                    recreate()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

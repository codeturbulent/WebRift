package com.litewebapps.app.ui

import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.EditText
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litewebapps.app.BuildConfig
import com.litewebapps.app.R
import com.litewebapps.app.data.AppPreferences
import com.litewebapps.app.data.WebAppRepository
import com.litewebapps.app.databinding.ActivitySettingsBinding
import com.litewebapps.app.util.WebIsolationHelper

/**
 * Global customization, isolation diagnostics, and JSON backup/restore screen.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: AppPreferences
    private lateinit var repository: WebAppRepository

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(repository.exportBackupJson().toByteArray(Charsets.UTF_8))
                }
                Toast.makeText(this, "Catalog exported successfully", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val json = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: return@registerForActivityResult
                val count = repository.importBackupJson(json)
                Toast.makeText(this, "Imported $count web app(s)", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPreferences(this)
        repository = WebAppRepository(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            v.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }

        bindState()
        setupListeners()
    }

    private fun bindState() {
        val checkedThemeBtn = when (prefs.themeMode) {
            AppPreferences.THEME_LIGHT -> R.id.btnThemeLight
            AppPreferences.THEME_DARK -> R.id.btnThemeDark
            else -> R.id.btnThemeSystem
        }
        binding.toggleTheme.check(checkedThemeBtn)
        binding.swDynamicColors.isChecked = prefs.dynamicColors
        val checkedEngineBtn = if (BuildConfig.GECKO_SUPPORTED && prefs.defaultEngine == AppPreferences.ENGINE_GECKO) {
            R.id.btnEngineGecko
        } else {
            R.id.btnEngineWebView
        }
        binding.toggleEngine.check(checkedEngineBtn)
        binding.tvEngineStatus.text = if (BuildConfig.GECKO_SUPPORTED) {
            "Both System WebView and Mozilla GeckoView are bundled. You can also override the engine per web app."
        } else {
            "Lite build includes System WebView only (~1.8 MB). Install WebRift-gecko-arm64 from Releases to enable GeckoView."
        }
        binding.swSeparateWindows.isChecked = prefs.separateWindows
        binding.swGlobalAdBlock.isChecked = prefs.globalAdBlock

        binding.tvIsolationStatus.setText(
            if (WebIsolationHelper.isMultiProfileSupported()) {
                R.string.multi_profile_supported
            } else {
                R.string.multi_profile_unsupported
            }
        )
    }

    private fun setupListeners() {
        binding.toggleTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnThemeLight -> AppPreferences.THEME_LIGHT
                R.id.btnThemeDark -> AppPreferences.THEME_DARK
                else -> AppPreferences.THEME_SYSTEM
            }
            if (prefs.themeMode != mode) {
                prefs.themeMode = mode
                prefs.applyThemeMode()
            }
        }

        binding.swDynamicColors.setOnCheckedChangeListener { _, checked ->
            prefs.dynamicColors = checked
            Toast.makeText(this, "Restart app to apply dynamic color change", Toast.LENGTH_SHORT).show()
        }

        binding.toggleEngine.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            if (checkedId == R.id.btnEngineGecko && !BuildConfig.GECKO_SUPPORTED) {
                binding.toggleEngine.check(R.id.btnEngineWebView)
                Toast.makeText(
                    this,
                    "Gecko engine requires the Gecko edition APK",
                    Toast.LENGTH_LONG
                ).show()
                return@addOnButtonCheckedListener
            }
            prefs.defaultEngine = if (checkedId == R.id.btnEngineGecko) {
                AppPreferences.ENGINE_GECKO
            } else {
                AppPreferences.ENGINE_WEBVIEW
            }
        }

        binding.swSeparateWindows.setOnCheckedChangeListener { _, checked ->
            prefs.separateWindows = checked
        }

        binding.swGlobalAdBlock.setOnCheckedChangeListener { _, checked ->
            prefs.globalAdBlock = checked
        }

        binding.btnCustomBlocklist.setOnClickListener { showCustomBlocklistDialog() }

        binding.btnBatterySettings.setOnClickListener {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "Battery optimization already unrestricted", Toast.LENGTH_SHORT).show()
            }
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        binding.btnExportBackup.setOnClickListener {
            exportLauncher.launch("webrift-backup.json")
        }

        binding.btnImportBackup.setOnClickListener {
            importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }
    }

    private fun showCustomBlocklistDialog() {
        val input = EditText(this).apply {
            hint = "One domain per line (e.g. tracker.example.com)"
            minLines = 4
            setText(prefs.customBlockedHosts.sorted().joinToString("\n"))
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Custom Blocked Domains")
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val hosts = input.text.toString()
                    .lines()
                    .map { it.trim().lowercase() }
                    .filter { it.isNotEmpty() }
                    .toSet()
                prefs.customBlockedHosts = hosts
                Toast.makeText(this, "Saved ${hosts.size} blocked domain(s)", Toast.LENGTH_SHORT).show()
            }
            .show()
    }
}

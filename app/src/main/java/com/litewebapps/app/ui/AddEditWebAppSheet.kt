package com.litewebapps.app.ui

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litewebapps.app.BuildConfig
import com.litewebapps.app.R
import com.litewebapps.app.data.ExternalLinkMode
import com.litewebapps.app.data.IconMode
import com.litewebapps.app.data.WebAppItem
import com.litewebapps.app.data.WebEngine
import com.litewebapps.app.databinding.BottomSheetAddEditAppBinding
import com.litewebapps.app.util.FaviconManager
import java.util.UUID

/**
 * Material 3 Bottom Sheet for creating or customizing an isolated web app entry.
 */
object AddEditWebAppSheet {
    fun show(
        context: Context,
        existing: WebAppItem? = null,
        onPickSvg: (((String) -> Unit) -> Unit)? = null,
        onPickCss: (((String) -> Unit) -> Unit)? = null,
        onSave: (WebAppItem) -> Unit
    ) {
        val dialog = BottomSheetDialog(context)
        val binding = BottomSheetAddEditAppBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(binding.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        val appId = existing?.id ?: UUID.randomUUID().toString()
        var selectedColor = existing?.accentColor ?: WebAppItem.DEFAULT_ACCENT_COLOR
        var selectedExternalMode = existing?.externalLinkMode ?: ExternalLinkMode.IN_APP
        var selectedIconMode = existing?.iconMode ?: IconMode.FAVICON
        var selectedEngine = existing?.engine ?: WebEngine.FOLLOW_DEFAULT
        var customSvgData = existing?.customSvg.orEmpty()
        var renderedSvgPreview: Bitmap? = existing?.let {
            FaviconManager.getCachedCustomSvgIcon(context, it.id)
        }
        val cachedFaviconPreview: Bitmap? = existing?.let {
            FaviconManager.getCachedIcon(context, it.id)
        }
        val previewHandler = Handler(Looper.getMainLooper())
        var previewRunnable: Runnable? = null

        if (existing != null) {
            binding.tvSheetTitle.setText(R.string.edit_app)
            binding.etName.setText(existing.name)
            binding.etUrl.setText(existing.url)
            binding.etCategory.setText(existing.category)
            binding.etIconLetter.setText(existing.customIconText)
            binding.swFavorite.isChecked = existing.isFavorite
            binding.swBiometricLock.isChecked = existing.requireBiometricLock
            binding.swIsolate.isChecked = existing.isolateEnvironment
            binding.swDesktopMode.isChecked = existing.desktopMode
            binding.swAdBlock.isChecked = existing.adBlockEnabled
            binding.swForceDark.isChecked = existing.forceDarkWeb
            binding.swImmersive.isChecked = existing.immersiveMode
            binding.swShowToolbar.isChecked = existing.showToolbar
            binding.swPullRefresh.isChecked = existing.pullToRefresh
            binding.swKeepAwake.isChecked = existing.keepAwakeInBackground
            binding.sliderZoom.value = existing.textZoom.toFloat()
            binding.tvZoomLabel.text = "Text Zoom: ${existing.textZoom}%"
            binding.swJavaScript.isChecked = existing.javaScriptEnabled
            binding.swCameraMic.isChecked = existing.allowCameraMic
            binding.swLocation.isChecked = existing.allowLocation
            binding.swDownloads.isChecked = existing.allowDownloads
            binding.swPopups.isChecked = existing.allowPopups
            binding.swThirdPartyCookies.isChecked = existing.allowThirdPartyCookies
            binding.etCustomUa.setText(existing.customUserAgent)
            binding.etCustomCss.setText(existing.customCss)
            binding.etCustomJs.setText(existing.customJs)
        } else {
            binding.etCategory.setText("General")
        }

        fun updateIconPreview() {
            val labelText = binding.etIconLetter.text?.toString()?.trim().orEmpty()
                .ifBlank { binding.etName.text?.toString()?.trim().orEmpty().ifBlank { "W" } }
            val monogram = FaviconManager.createMonogramIcon(labelText, selectedColor)

            binding.tilIconLetter.visibility =
                if (selectedIconMode == IconMode.MONOGRAM) View.VISIBLE else View.GONE
            binding.btnPickSvg.visibility =
                if (selectedIconMode == IconMode.CUSTOM_SVG) View.VISIBLE else View.GONE

            when (selectedIconMode) {
                IconMode.FAVICON -> {
                    binding.ivIconPreview.setImageBitmap(cachedFaviconPreview ?: monogram)
                }
                IconMode.MONOGRAM -> binding.ivIconPreview.setImageBitmap(monogram)
                IconMode.CUSTOM_SVG -> {
                    binding.btnPickSvg.text = if (customSvgData.isNotBlank()) {
                        "Change Custom .svg Icon"
                    } else {
                        "Upload Custom .svg Icon"
                    }
                    binding.ivIconPreview.setImageBitmap(renderedSvgPreview ?: monogram)
                }
            }
        }

        binding.toggleIconMode.check(
            when (selectedIconMode) {
                IconMode.FAVICON -> R.id.btnIconFavicon
                IconMode.MONOGRAM -> R.id.btnIconLetter
                IconMode.CUSTOM_SVG -> R.id.btnIconSvg
            }
        )
        binding.toggleAppEngine.check(
            when (selectedEngine) {
                WebEngine.WEBVIEW -> R.id.btnAppEngineWebView
                WebEngine.GECKO -> R.id.btnAppEngineGecko
                WebEngine.FOLLOW_DEFAULT -> R.id.btnAppEngineDefault
            }
        )
        binding.toggleAppEngine.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            if (checkedId == R.id.btnAppEngineGecko && !BuildConfig.GECKO_SUPPORTED) {
                Toast.makeText(
                    context,
                    "Gecko engine requires the WebRift Gecko APK (falling back to WebView here)",
                    Toast.LENGTH_LONG
                ).show()
            }
            selectedEngine = when (checkedId) {
                R.id.btnAppEngineWebView -> WebEngine.WEBVIEW
                R.id.btnAppEngineGecko -> WebEngine.GECKO
                else -> WebEngine.FOLLOW_DEFAULT
            }
        }
        updateIconPreview()

        binding.toggleIconMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            selectedIconMode = when (checkedId) {
                R.id.btnIconLetter -> IconMode.MONOGRAM
                R.id.btnIconSvg -> IconMode.CUSTOM_SVG
                else -> IconMode.FAVICON
            }
            updateIconPreview()
        }

        val previewTextWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                previewRunnable?.let { previewHandler.removeCallbacks(it) }
                val r = Runnable { updateIconPreview() }
                previewRunnable = r
                previewHandler.postDelayed(r, 100L)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        }
        dialog.setOnDismissListener {
            previewRunnable?.let { previewHandler.removeCallbacks(it) }
        }
        binding.etName.addTextChangedListener(previewTextWatcher)
        binding.etIconLetter.addTextChangedListener(previewTextWatcher)

        binding.btnPickSvg.setOnClickListener {
            val picker = onPickSvg
            if (picker == null) {
                Toast.makeText(context, "SVG picker unavailable here", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            picker { svgText ->
                customSvgData = svgText
                val hostActivity = context as? Activity
                if (hostActivity != null) {
                    FaviconManager.renderSvgToCacheAsync(hostActivity, appId, svgText) { bmp ->
                        renderedSvgPreview = bmp
                        updateIconPreview()
                        if (bmp == null) {
                            Toast.makeText(context, "Could not preview SVG", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    updateIconPreview()
                }
            }
        }

        binding.btnPickCss.setOnClickListener {
            val picker = onPickCss
            if (picker == null) {
                Toast.makeText(context, "CSS picker unavailable here", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            picker { cssText ->
                binding.etCustomCss.setText(cssText)
                Toast.makeText(context, "Loaded CSS theme (${cssText.length} chars)", Toast.LENGTH_SHORT).show()
            }
        }

        binding.sliderZoom.addOnChangeListener { _, value, _ ->
            binding.tvZoomLabel.text = "Text Zoom: ${value.toInt()}%"
        }

        renderColorSwatches(context, binding.colorSwatchRow, selectedColor) { color ->
            selectedColor = color
            updateIconPreview()
        }

        val modeLabels = arrayOf(
            "Open all links inside app",
            "Ask when leaving domain",
            "Open outside links in default browser"
        )
        val btnExt = com.google.android.material.button.MaterialButton(
            context,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = "External Links: ${modeLabels[selectedExternalMode.ordinal]}"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * context.resources.displayMetrics.density).toInt() }
            setOnClickListener {
                MaterialAlertDialogBuilder(context)
                    .setTitle("External Link Behavior")
                    .setSingleChoiceItems(modeLabels, selectedExternalMode.ordinal) { d, which ->
                        selectedExternalMode = ExternalLinkMode.entries[which]
                        text = "External Links: ${modeLabels[which]}"
                        d.dismiss()
                    }
                    .show()
            }
        }
        val parentLayout = binding.swThirdPartyCookies.parent as LinearLayout
        val idx = parentLayout.indexOfChild(binding.swThirdPartyCookies)
        parentLayout.addView(btnExt, idx + 1)

        binding.btnCancel.setOnClickListener { dialog.dismiss() }
        binding.btnSave.setOnClickListener {
            val rawUrl = binding.etUrl.text?.toString()?.trim().orEmpty()
            val normalizedUrl = WebAppItem.normalizeUrl(rawUrl)
            if (normalizedUrl.isBlank()) {
                binding.etUrl.error = "Enter a valid website URL"
                return@setOnClickListener
            }

            if (selectedIconMode == IconMode.CUSTOM_SVG && customSvgData.isBlank()) {
                Toast.makeText(context, "Please upload a .svg file or pick another icon style", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val rawName = binding.etName.text?.toString()?.trim().orEmpty()
            val fallbackName = try {
                java.net.URI(normalizedUrl).host?.removePrefix("www.") ?: "Web App"
            } catch (_: Exception) {
                "Web App"
            }
            val finalName = rawName.ifBlank { fallbackName }
            val category = binding.etCategory.text?.toString()?.trim().orEmpty().ifBlank { "General" }
            val profileName = existing?.profileName?.ifBlank { "app_$appId" } ?: "app_$appId"

            val result = WebAppItem(
                id = appId,
                name = finalName,
                url = normalizedUrl,
                category = category,
                isFavorite = binding.swFavorite.isChecked,
                requireBiometricLock = binding.swBiometricLock.isChecked,
                accentColor = selectedColor,
                iconMode = selectedIconMode,
                customIconText = binding.etIconLetter.text?.toString()?.trim().orEmpty(),
                customSvg = customSvgData,
                profileName = profileName,
                isolateEnvironment = binding.swIsolate.isChecked,
                desktopMode = binding.swDesktopMode.isChecked,
                customUserAgent = binding.etCustomUa.text?.toString()?.trim().orEmpty(),
                javaScriptEnabled = binding.swJavaScript.isChecked,
                domStorageEnabled = binding.swJavaScript.isChecked,
                allowThirdPartyCookies = binding.swThirdPartyCookies.isChecked,
                allowPopups = binding.swPopups.isChecked,
                allowCameraMic = binding.swCameraMic.isChecked,
                allowLocation = binding.swLocation.isChecked,
                allowDownloads = binding.swDownloads.isChecked,
                adBlockEnabled = binding.swAdBlock.isChecked,
                forceDarkWeb = binding.swForceDark.isChecked,
                immersiveMode = binding.swImmersive.isChecked,
                showToolbar = binding.swShowToolbar.isChecked,
                pullToRefresh = binding.swPullRefresh.isChecked,
                keepAwakeInBackground = binding.swKeepAwake.isChecked,
                engine = selectedEngine,
                externalLinkMode = selectedExternalMode,
                customCss = binding.etCustomCss.text?.toString()?.trim().orEmpty(),
                customJs = binding.etCustomJs.text?.toString()?.trim().orEmpty(),
                textZoom = binding.sliderZoom.value.toInt(),
                createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                lastOpenedAt = existing?.lastOpenedAt ?: 0L
            )
            onSave(result)
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun renderColorSwatches(
        context: Context,
        container: LinearLayout,
        initialColor: Int,
        onSelected: (Int) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        val sizePx = (32 * density).toInt()
        val marginPx = (8 * density).toInt()
        var currentColor = initialColor

        fun rebuild() {
            container.removeAllViews()
            WebAppItem.ACCENT_PALETTE.forEach { color ->
                val swatch = FrameLayout(context).apply {
                    layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                        marginEnd = marginPx
                    }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(color)
                        if (color == currentColor) {
                            setStroke((3 * density).toInt(), 0xFF1D1B20.toInt())
                        }
                    }
                    setOnClickListener {
                        currentColor = color
                        onSelected(color)
                        rebuild()
                    }
                }
                container.addView(swatch)
            }
        }
        rebuild()
    }
}

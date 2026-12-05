package com.litewebapps.app.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litewebapps.app.R
import com.litewebapps.app.data.AppPreferences
import com.litewebapps.app.data.WebAppItem
import com.litewebapps.app.data.WebAppRepository
import com.litewebapps.app.databinding.ActivityMainBinding
import com.litewebapps.app.util.BiometricHelper
import com.litewebapps.app.util.FaviconManager
import com.litewebapps.app.util.ShortcutHelper
import com.litewebapps.app.util.SvgPickerHelper
import com.litewebapps.app.util.WebIsolationHelper
import java.util.UUID

/**
 * Material 3 Catalog Home Screen displaying all user-added web apps.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: WebAppRepository
    private lateinit var prefs: AppPreferences
    private lateinit var adapter: WebAppAdapter
    private val svgPicker = SvgPickerHelper(this)

    private var allApps: List<WebAppItem> = emptyList()
    private var selectedFilter: String = FILTER_ALL
    private var searchQuery: String = ""
    private var lastCatalogVersion: Long = -1L
    private var lastCategories: Set<String> = emptySet()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var searchRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = WebAppRepository(this)
        prefs = AppPreferences(this)

        applyInsets()
        setupRecycler()
        setupListeners()
        refreshCatalog()
        warmUpWebViewWhenIdle()
    }

    override fun onResume() {
        super.onResume()
        if (lastCatalogVersion != repository.version()) {
            refreshCatalog()
        }
    }

    override fun onDestroy() {
        searchRunnable?.let { mainHandler.removeCallbacks(it) }
        super.onDestroy()
    }

    private fun warmUpWebViewWhenIdle() {
        if (webViewWarmedUp) return
        Looper.myQueue().addIdleHandler {
            if (!webViewWarmedUp) {
                webViewWarmedUp = true
                runCatching { android.webkit.WebSettings.getDefaultUserAgent(applicationContext) }
            }
            false
        }
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootCoordinator) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.recyclerApps.updatePadding(bottom = bars.bottom + dp(88))
            val fabLp = binding.fabAddApp.layoutParams as androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams
            fabLp.bottomMargin = bars.bottom + dp(16)
            binding.fabAddApp.layoutParams = fabLp
            insets
        }
    }

    private fun setupRecycler() {
        adapter = WebAppAdapter(
            isGrid = prefs.gridLayout,
            onOpen = { item -> openWebApp(item) },
            onMenu = { item, anchor -> showItemMenu(item, anchor) }
        )
        applyLayoutManager()
        binding.recyclerApps.adapter = adapter

        val touchCallback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = canDragReorder()

            override fun onMove(
                rv: RecyclerView,
                source: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                adapter.moveItem(source.bindingAdapterPosition, target.bindingAdapterPosition)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(rv, viewHolder)
                if (canDragReorder()) {
                    repository.saveOrder(adapter.currentOrderIds())
                    allApps = repository.getAll()
                }
            }
        }
        ItemTouchHelper(touchCallback).attachToRecyclerView(binding.recyclerApps)
    }

    private fun canDragReorder(): Boolean =
        prefs.sortOrder == AppPreferences.SORT_CUSTOM &&
            selectedFilter == FILTER_ALL &&
            searchQuery.isEmpty()

    private fun applyLayoutManager() {
        val grid = prefs.gridLayout
        binding.recyclerApps.layoutManager = if (grid) {
            GridLayoutManager(this, 2)
        } else {
            LinearLayoutManager(this)
        }
        adapter.setGridMode(grid)
        binding.btnToggleLayout.setIconResource(
            if (grid) R.drawable.ic_view_list else R.drawable.ic_view_grid
        )
    }

    private fun setupListeners() {
        binding.btnSort.setOnClickListener { showSortMenu(it) }

        binding.btnToggleLayout.setOnClickListener {
            prefs.gridLayout = !prefs.gridLayout
            applyLayoutManager()
        }

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        val openAddSheet: (View) -> Unit = {
            AddEditWebAppSheet.show(this, onPickSvg = svgPicker::pickSvg, onPickCss = svgPicker::pickCss) { newItem ->
                repository.save(newItem)
                refreshCatalog()
            }
        }
        binding.fabAddApp.setOnClickListener(openAddSheet)
        binding.btnEmptyAdd.setOnClickListener(openAddSheet)

        binding.btnAddSamples.setOnClickListener {
            seedStarterApps()
            refreshCatalog()
        }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString()?.trim().orEmpty()
                if (query == searchQuery) return
                searchQuery = query
                searchRunnable?.let { mainHandler.removeCallbacks(it) }
                val runnable = Runnable { applyFilter() }
                searchRunnable = runnable
                mainHandler.postDelayed(runnable, 100L)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun refreshCatalog() {
        allApps = repository.getAll()
        lastCatalogVersion = repository.version()
        rebuildCategoryChips()
        applyFilter()
    }

    private fun rebuildCategoryChips() {
        val categories = linkedSetOf(FILTER_ALL, FILTER_FAVORITES)
        allApps.map { it.category.trim() }.filter { it.isNotEmpty() }.forEach { categories.add(it) }

        if (!categories.contains(selectedFilter)) {
            selectedFilter = FILTER_ALL
        }

        if (categories == lastCategories) return
        lastCategories = categories.toSet()

        val chipGroup = binding.chipGroupCategories
        chipGroup.setOnCheckedStateChangeListener(null)
        chipGroup.removeAllViews()

        categories.forEach { cat ->
            val chip = Chip(this).apply {
                setChipDrawable(
                    ChipDrawable.createFromAttributes(
                        this@MainActivity,
                        null,
                        0,
                        com.google.android.material.R.style.Widget_Material3_Chip_Filter
                    )
                )
                text = when (cat) {
                    FILTER_ALL -> getString(R.string.chip_all)
                    FILTER_FAVORITES -> getString(R.string.chip_favorites)
                    else -> cat
                }
                isCheckable = true
                isChecked = (cat == selectedFilter)
                tag = cat
            }
            chipGroup.addView(chip)
        }

        chipGroup.setOnCheckedStateChangeListener { group, checkedIds ->
            val checkedId = checkedIds.firstOrNull()
            val chip = checkedId?.let { group.findViewById<Chip>(it) }
            selectedFilter = chip?.tag as? String ?: FILTER_ALL
            applyFilter()
        }
    }

    private fun applyFilter() {
        val filtered = allApps.filter { app ->
            val matchesFilter = when (selectedFilter) {
                FILTER_ALL -> true
                FILTER_FAVORITES -> app.isFavorite
                else -> app.category.equals(selectedFilter, ignoreCase = true)
            }
            val matchesSearch = if (searchQuery.isEmpty()) {
                true
            } else {
                app.name.contains(searchQuery, ignoreCase = true) ||
                    app.url.contains(searchQuery, ignoreCase = true) ||
                    app.category.contains(searchQuery, ignoreCase = true)
            }
            matchesFilter && matchesSearch
        }

        val sorted = when (prefs.sortOrder) {
            AppPreferences.SORT_RECENT -> filtered.sortedByDescending { it.lastOpenedAt }
            AppPreferences.SORT_NAME -> filtered.sortedBy { it.name.lowercase() }
            AppPreferences.SORT_FAVORITES -> filtered.sortedWith(
                compareByDescending<WebAppItem> { it.isFavorite }.thenBy { it.name.lowercase() }
            )
            else -> filtered
        }

        adapter.dragEnabled = canDragReorder()
        adapter.submitList(sorted)
        val showEmpty = allApps.isEmpty()
        binding.emptyState.visibility = if (showEmpty) View.VISIBLE else View.GONE
        binding.recyclerApps.visibility = if (showEmpty) View.GONE else View.VISIBLE
    }

    private fun showSortMenu(anchor: View) {
        val sortLabels = arrayOf(
            "Custom Order (Long-press & drag)",
            "Recently Opened",
            "Name (A–Z)",
            "Favorites First"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Sort Catalog")
            .setSingleChoiceItems(sortLabels, prefs.sortOrder.coerceIn(0, 3)) { dialog, which ->
                prefs.sortOrder = which
                applyFilter()
                if (which == AppPreferences.SORT_CUSTOM) {
                    Toast.makeText(this, "Long-press and drag cards to reorder", Toast.LENGTH_SHORT).show()
                }
                dialog.dismiss()
            }
            .show()
    }

    private fun openWebApp(item: WebAppItem) {
        val launch: () -> Unit = {
            repository.markOpened(item.id)
            ShortcutHelper.launchApp(this, item)
        }
        if (item.requireBiometricLock) {
            BiometricHelper.authenticate(this, item.name, onSuccess = {
                BiometricHelper.markUnlocked(item.id)
                launch()
            })
        } else {
            launch()
        }
    }

    private fun showItemMenu(item: WebAppItem, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.apply {
            add(0, MENU_OPEN, 0, "Open App")
            add(0, MENU_EDIT, 1, "Customize / Edit")
            add(0, MENU_FAVORITE, 2, if (item.isFavorite) "Remove Favorite" else "Add to Favorites")
            add(0, MENU_PIN, 3, "Pin to Home Screen")
            add(0, MENU_REFRESH_ICON, 4, "Refresh Favicon")
            add(0, MENU_DUPLICATE, 5, "Duplicate (New Sandbox)")
            add(0, MENU_CLEAR_DATA, 6, "Clear Enclosed Data")
            add(0, MENU_DELETE, 7, "Delete")
        }
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                MENU_OPEN -> openWebApp(item)
                MENU_EDIT -> AddEditWebAppSheet.show(this, item, onPickSvg = svgPicker::pickSvg, onPickCss = svgPicker::pickCss) { updated ->
                    repository.save(updated)
                    if (updated.url != item.url) {
                        FaviconManager.deleteIcon(this, updated.id)
                    }
                    refreshCatalog()
                    adapter.refreshItemById(updated.id)
                }
                MENU_FAVORITE -> {
                    repository.save(item.copy(isFavorite = !item.isFavorite))
                    refreshCatalog()
                }
                MENU_PIN -> ShortcutHelper.pinShortcut(this, item)
                MENU_REFRESH_ICON -> {
                    FaviconManager.refreshIconAsync(this, item) { bmp ->
                        adapter.refreshItemById(item.id)
                        val msg = if (bmp != null) "Favicon updated" else "Could not fetch favicon"
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                }
                MENU_DUPLICATE -> {
                    val newId = UUID.randomUUID().toString()
                    val clone = item.copy(
                        id = newId,
                        name = "${item.name} (2)",
                        profileName = "app_$newId",
                        isolateEnvironment = true,
                        createdAt = System.currentTimeMillis(),
                        lastOpenedAt = 0L
                    )
                    repository.save(clone)
                    refreshCatalog()
                }
                MENU_CLEAR_DATA -> {
                    WebIsolationHelper.clearAppEnvironment(item, context = this)
                    Toast.makeText(this, R.string.data_cleared, Toast.LENGTH_SHORT).show()
                }
                MENU_DELETE -> confirmDelete(item)
            }
            true
        }
        popup.show()
    }

    private fun confirmDelete(item: WebAppItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete ${item.name}?")
            .setMessage("This removes the app and clears its enclosed cookies & site storage.")
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                WebIsolationHelper.clearAppEnvironment(item, context = this)
                FaviconManager.deleteIcon(this, item.id)
                repository.delete(item.id)
                refreshCatalog()
            }
            .show()
    }

    private fun seedStarterApps() {
        val samples = listOf(
            WebAppItem(
                name = "Wikipedia",
                url = "https://en.m.wikipedia.org",
                category = "Reference",
                accentColor = 0xFF475D92.toInt()
            ),
            WebAppItem(
                name = "GitHub",
                url = "https://github.com",
                category = "Dev",
                isFavorite = true,
                accentColor = 0xFF6750A4.toInt()
            ),
            WebAppItem(
                name = "DuckDuckGo",
                url = "https://duckduckgo.com",
                category = "Search",
                accentColor = 0xFF8C5000.toInt()
            ),
            WebAppItem(
                name = "YouTube",
                url = "https://m.youtube.com",
                category = "Media",
                accentColor = 0xFFB3261E.toInt()
            )
        )
        samples.reversed().forEach { repository.save(it) }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val FILTER_ALL = "__all__"
        private const val FILTER_FAVORITES = "__favorites__"
        @Volatile
        private var webViewWarmedUp = false

        private const val MENU_OPEN = 1
        private const val MENU_EDIT = 2
        private const val MENU_FAVORITE = 3
        private const val MENU_PIN = 4
        private const val MENU_DUPLICATE = 5
        private const val MENU_CLEAR_DATA = 6
        private const val MENU_DELETE = 7
        private const val MENU_REFRESH_ICON = 8
    }
}

package com.todomd

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Главный экран NotumDo:
 * - Папки («Все», «Работа», «Дом», «Хобби»)
 * - Умные карточки 2×2 («Запланировано», «Входящие», «Важное», «Завершено»)
 * - Пользовательские списки («МОИ СПИСКИ») с превью задач и цветными счётчиками
 * - Плавающая нижняя панель навигации («Главная», «Календарь», «Файлы», «Профиль») и FAB «+»
 */
class MainActivity : Activity() {

    private enum class BottomTab(val label: String, val iconRes: Int) {
        HOME("Главная", R.drawable.ic_nav_home),
        CALENDAR("Календарь", R.drawable.ic_nav_calendar),
        FILES("Файлы", R.drawable.ic_nav_files),
        PROFILE("Профиль", R.drawable.ic_nav_profile)
    }

    private data class NavTabViews(
        val root: LinearLayout,
        val icon: ImageView,
        val label: TextView,
        val activeBg: GradientDrawable
    )

    private data class SmartCardViews(
        val card: LinearLayout,
        val badge: TextView
    )

    private data class CalendarDayViews(
        val card: LinearLayout,
        val bg: GradientDrawable,
        val dowTv: TextView,
        val numTv: TextView,
        var date: LocalDate
    )

    private data class FileFilterChipViews(
        val folder: Folder,
        val view: TextView,
        val bg: GradientDrawable
    )

    private data class MarkdownFileEntry(
        val file: File,
        val taskId: String,
        val previewTitle: String,
        val sizeBytes: Long,
        val lastModified: Long
    )

    companion object {
        const val ACTION_NEW_TASK = "com.todomd.ACTION_NEW_TASK"
        const val ACTION_NEW_TODAY_TASK = "com.todomd.ACTION_NEW_TODAY_TASK"
        private val RU_LOCALE: Locale = Locale.forLanguageTag("ru")
        private val DAY_NUM_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("d", RU_LOCALE)
        private val DAY_SHORT_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("EE", RU_LOCALE)
        private val FULL_DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm", RU_LOCALE)
        private val FULL_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy", RU_LOCALE)
        private val COLOR_CHIP_TEXT: Int = Color.parseColor("#E4E5EC")
        private val COLOR_FILE_ICON_BG: Int = Color.parseColor("#243054")
    }

    private lateinit var store: Store
    private lateinit var listStore: ListStore

    private lateinit var normalHeaderRow: LinearLayout
    private lateinit var headerTitleView: TextView
    private lateinit var searchHeaderRow: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchClearBtn: View
    private lateinit var searchOverlay: FrameLayout
    private lateinit var searchEmptyView: TextView
    private lateinit var searchAdapter: TaskAdapter

    private lateinit var homeScroll: ScrollView
    private lateinit var folderChipsRow: LinearLayout
    private lateinit var dotsRow: LinearLayout
    private lateinit var dotDrawables: Array<GradientDrawable>
    private lateinit var cardScheduled: SmartCardViews
    private lateinit var cardInbox: SmartCardViews
    private lateinit var cardStarred: SmartCardViews
    private lateinit var cardDone: SmartCardViews
    private lateinit var customListsContainer: LinearLayout
    private var lastPlannedItems: List<TaskListItem> = emptyList()
    private var hasLoadedHome: Boolean = false

    private lateinit var calendarContainer: LinearLayout
    private lateinit var calendarDaysRow: LinearLayout
    private val calendarDayViews = mutableListOf<CalendarDayViews>()
    private var calendarDayRangeStart: LocalDate? = null
    private lateinit var calendarDateTitle: TextView
    private lateinit var calendarListContainer: LinearLayout
    private var selectedCalendarDate: LocalDate = LocalDate.now()
    private var lastScheduledItems: List<TaskListItem> = emptyList()
    private var hasLoadedCalendar: Boolean = false

    private lateinit var filesContainer: LinearLayout
    private lateinit var filesFilterRow: LinearLayout
    private val fileFilterChips = mutableListOf<FileFilterChipViews>()
    private lateinit var filesRecyclerView: RecyclerView
    private lateinit var filesEmptyView: TextView
    private lateinit var filesAdapter: MarkdownFileAdapter
    private var selectedFileFolder: Folder = Folder.PLANNED

    private lateinit var profileContainer: ScrollView
    private lateinit var profileContent: LinearLayout
    private lateinit var profileActiveStat: TextView
    private lateinit var profileDoneStat: TextView
    private lateinit var profileListsStat: TextView

    private lateinit var fabBtn: FrameLayout
    private lateinit var bottomNavBar: LinearLayout
    private val navTabViews = mutableMapOf<BottomTab, NavTabViews>()

    private var currentTab: BottomTab = BottomTab.HOME
    private var selectedFolder: String = ListStore.FOLDER_ALL
    private var isSearchOpen: Boolean = false
    private var navBottomInset: Int = 0

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var reloadJob: Job? = null
    private var searchJob: Job? = null
    private var previewJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store.get(this)
        listStore = ListStore.get(this)
        setupSystemBars()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)

        savedInstanceState?.let { b ->
            currentTab = BottomTab.values().getOrElse(b.getInt("bottom_tab", 0)) { BottomTab.HOME }
            selectedFolder = b.getString("selected_folder") ?: ListStore.FOLDER_ALL
            b.getString("cal_date")?.let {
                runCatching { LocalDate.parse(it) }.getOrNull()?.let { d -> selectedCalendarDate = d }
            }
        }

        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Pal.BG)
            fitsSystemWindows = true
        }

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Pal.BG)
        }

        mainCol.addView(buildTopHeader(), LinearLayout.LayoutParams(MATCH, WRAP))

        val bodyFrame = FrameLayout(this)
        homeScroll = buildHomeTab()
        calendarContainer = buildCalendarTab()
        filesContainer = buildFilesTab()
        profileContainer = buildProfileTab()
        searchOverlay = buildSearchOverlay()

        bodyFrame.addView(homeScroll, FrameLayout.LayoutParams(MATCH, MATCH))
        bodyFrame.addView(calendarContainer, FrameLayout.LayoutParams(MATCH, MATCH))
        bodyFrame.addView(filesContainer, FrameLayout.LayoutParams(MATCH, MATCH))
        bodyFrame.addView(profileContainer, FrameLayout.LayoutParams(MATCH, MATCH))
        bodyFrame.addView(searchOverlay, FrameLayout.LayoutParams(MATCH, MATCH))

        mainCol.addView(bodyFrame, LinearLayout.LayoutParams(MATCH, 0, 1f))
        rootFrame.addView(mainCol, FrameLayout.LayoutParams(MATCH, MATCH))

        // Floating Action Button (+)
        fabBtn = buildFab()
        rootFrame.addView(
            fabBtn,
            FrameLayout.LayoutParams(dp(56), dp(56)).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                rightMargin = dp(20)
                bottomMargin = dp(90)
            }
        )

        // Floating Translucent Bottom Navigation Pill
        bottomNavBar = buildBottomNav()
        rootFrame.addView(
            bottomNavBar,
            FrameLayout.LayoutParams(MATCH, dp(64)).apply {
                gravity = Gravity.BOTTOM
                leftMargin = dp(16)
                rightMargin = dp(16)
                bottomMargin = dp(14)
            }
        )

        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            mainCol.setPadding(sysBars.left, sysBars.top, sysBars.right, 0)
            navBottomInset = sysBars.bottom
            updateFloatingMargins()
            insets
        }

        setContentView(rootFrame)
        selectBottomTab(currentTab, reloadNow = false)

        if (savedInstanceState == null) {
            handleShortcutIntent(intent)
        }
    }

    private fun updateFloatingMargins() {
        (bottomNavBar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.bottomMargin = dp(14) + navBottomInset
            bottomNavBar.layoutParams = lp
        }
        (fabBtn.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.bottomMargin = dp(90) + navBottomInset
            fabBtn.layoutParams = lp
        }
        homeScroll.getChildAt(0)?.setPadding(0, dp(4), 0, dp(128) + navBottomInset)
        calendarListContainer.setPadding(dp(16), 0, dp(16), dp(128) + navBottomInset)
        filesRecyclerView.setPadding(dp(16), 0, dp(16), dp(128) + navBottomInset)
        profileContent.setPadding(dp(16), dp(8), dp(16), dp(128) + navBottomInset)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShortcutIntent(intent)
    }

    private fun handleShortcutIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_NEW_TASK -> {
                intent.action = null
                startActivity(Intent(this, TaskActivity::class.java))
            }
            ACTION_NEW_TODAY_TASK -> {
                intent.action = null
                startActivity(Intent(this, TaskActivity::class.java).putExtra("today", true))
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("bottom_tab", currentTab.ordinal)
        outState.putString("selected_folder", selectedFolder)
        outState.putString("cal_date", selectedCalendarDate.toString())
    }

    override fun onResume() {
        super.onResume()
        reloadCurrentTab()
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (isSearchOpen) {
            closeSearch()
            return
        }
        if (currentTab != BottomTab.HOME) {
            selectBottomTab(BottomTab.HOME)
            return
        }
        super.onBackPressed()
    }

    // ==================== TOP HEADER & INLINE SEARCH ====================

    private fun buildTopHeader(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Pal.BG)
        }

        normalHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(12), dp(8), dp(6))
        }
        headerTitleView = label(getString(R.string.app_name), 26f, Pal.TEXT, bold = true).apply {
            letterSpacing = -0.02f
        }
        normalHeaderRow.addView(headerTitleView, LinearLayout.LayoutParams(0, WRAP, 1f))
        normalHeaderRow.addView(icon(R.drawable.ic_search, Pal.TEXT, box = 44, pad = 10) {
            openSearch()
        })
        normalHeaderRow.addView(icon(R.drawable.ic_more, Pal.TEXT, box = 44, pad = 10) { v ->
            showMainMenu(v)
        })

        searchHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(10), dp(12), dp(8))
            visibility = View.GONE
        }
        searchInput = EditText(this).apply {
            hint = "Поиск по всем задачам"
            setTextColor(Pal.TEXT)
            setHintTextColor(Pal.SYNTAX)
            textSize = 15.5f
            background = null
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(8), 0, dp(8), 0)
        }
        searchClearBtn = icon(R.drawable.ic_close, Pal.DIM, box = 36, pad = 8) {
            searchInput.text.clear()
            searchInput.requestFocus()
            showKeyboard(searchInput)
        }.apply { visibility = View.GONE }

        val searchBox = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = roundStrokeBg(Pal.CARD, Pal.CARD_STROKE, 1f, 14)
            setPadding(dp(10), 0, dp(4), 0)
        }
        val searchIconInside = ImageView(this).apply {
            setImageResource(R.drawable.ic_search)
            setColorFilter(Pal.DIM)
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                marginEnd = dp(4)
            }
        }
        searchBox.addView(searchIconInside)
        searchBox.addView(searchInput, LinearLayout.LayoutParams(0, MATCH, 1f))
        searchBox.addView(searchClearBtn)

        searchHeaderRow.addView(icon(R.drawable.ic_back, Pal.TEXT, box = 44, pad = 10) {
            closeSearch()
        })
        searchHeaderRow.addView(searchBox, LinearLayout.LayoutParams(0, dp(44), 1f))

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val text = s?.toString().orEmpty()
                searchClearBtn.visibility = if (text.isNotEmpty()) View.VISIBLE else View.GONE
                performGlobalSearch(text)
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard(searchInput)
                true
            } else false
        }

        wrap.addView(normalHeaderRow)
        wrap.addView(searchHeaderRow)
        return wrap
    }

    private fun buildSearchOverlay(): FrameLayout {
        searchAdapter = TaskAdapter(
            this,
            Mode.PLANNED,
            onCheck = { item ->
                uiScope.launch {
                    withContext(Dispatchers.IO) {
                        if (item.completed != null) store.restore(item.id) else store.complete(item.id)
                    }
                    performGlobalSearch(searchInput.text.toString(), debounce = false)
                }
            },
            onStar = { item ->
                uiScope.launch {
                    withContext(Dispatchers.IO) { store.toggleStar(item.id) }
                    performGlobalSearch(searchInput.text.toString(), debounce = false)
                }
            },
            onOpen = { item ->
                startActivity(Intent(this, TaskActivity::class.java).putExtra("id", item.id))
            },
            onEmptyChanged = { isEmpty ->
                searchEmptyView.visibility = if (isEmpty) View.VISIBLE else View.GONE
            }
        )
        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = searchAdapter
            setPadding(0, dp(4), 0, dp(110))
            clipToPadding = false
        }
        searchEmptyView = label("Введите запрос для поиска", 15f, Pal.DIM).apply {
            gravity = Gravity.CENTER
            visibility = View.VISIBLE
        }
        return FrameLayout(this).apply {
            setBackgroundColor(Pal.BG)
            visibility = View.GONE
            addView(rv, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(searchEmptyView, FrameLayout.LayoutParams(MATCH, MATCH))
        }
    }

    private fun openSearch() {
        isSearchOpen = true
        normalHeaderRow.visibility = View.GONE
        searchHeaderRow.visibility = View.VISIBLE
        searchOverlay.visibility = View.VISIBLE
        fabBtn.visibility = View.GONE
        bottomNavBar.visibility = View.GONE
        searchInput.requestFocus()
        showKeyboard(searchInput)
        performGlobalSearch(searchInput.text.toString(), debounce = false)
    }

    private fun closeSearch() {
        isSearchOpen = false
        hideKeyboard(searchInput)
        searchInput.text.clear()
        searchHeaderRow.visibility = View.GONE
        normalHeaderRow.visibility = View.VISIBLE
        searchOverlay.visibility = View.GONE
        fabBtn.visibility = View.VISIBLE
        bottomNavBar.visibility = View.VISIBLE
        reloadCurrentTab()
    }

    private fun performGlobalSearch(query: String, debounce: Boolean = true) {
        searchJob?.cancel()
        val clean = query.trim()
        if (clean.isEmpty()) {
            searchEmptyView.text = "Введите запрос для поиска"
            searchAdapter.set(emptyList(), "")
            return
        }
        searchEmptyView.text = "Ничего не найдено"
        searchJob = uiScope.launch {
            if (debounce) delay(150)
            val planned = store.searchListItems(clean, Folder.PLANNED)
            val done = store.searchListItems(clean, Folder.DONE)
            searchAdapter.set(planned + done, clean)
        }
    }

    // ==================== TAB 0: HOME DASHBOARD (NotumDo) ====================

    private fun buildHomeTab(): ScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(128))
        }

        // Папки
        content.addView(
            label("Папки", 13.5f, Pal.DIM).apply {
                typeface = Pal.FONT_MEDIUM
                setPadding(dp(20), dp(4), dp(20), dp(10))
            }
        )

        folderChipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        val folderScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(folderChipsRow)
        }
        content.addView(folderScroll, LinearLayout.LayoutParams(MATCH, WRAP))

        // Индикатор точек (• • •) — создаём один раз и перекрашиваем при переключении папок
        dotsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(14))
        }
        dotDrawables = Array(3) { i ->
            val bg = circleBg(if (i == 0) Pal.BLUE else Pal.DOT_INACTIVE)
            val dot = View(this).apply { background = bg }
            dotsRow.addView(dot, LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                if (i < 2) marginEnd = dp(8)
            })
            bg
        }
        content.addView(dotsRow, LinearLayout.LayoutParams(MATCH, WRAP))

        // Сетка 2×2 умных карточек
        val gridCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        cardScheduled = createSmartCard(
            title = "Запланировано",
            iconRes = R.drawable.ic_nav_calendar,
            accentColor = Pal.BLUE
        ) {
            openTaskList(TaskListActivity.MODE_SCHEDULED, null, "Запланировано")
        }
        cardInbox = createSmartCard(
            title = "Входящие",
            iconRes = R.drawable.ic_inbox,
            accentColor = Pal.ORANGE
        ) {
            openTaskList(TaskListActivity.MODE_INBOX, null, "Входящие")
        }
        cardStarred = createSmartCard(
            title = "Важное",
            iconRes = R.drawable.ic_spark_star,
            accentColor = Pal.PINK
        ) {
            openTaskList(TaskListActivity.MODE_STARRED, null, "Важное")
        }
        cardDone = createSmartCard(
            title = "Завершено",
            iconRes = R.drawable.ic_check_ring,
            accentColor = Pal.GREEN
        ) {
            openTaskList(TaskListActivity.MODE_DONE, null, "Завершено")
        }

        row1.addView(cardScheduled.card, LinearLayout.LayoutParams(0, dp(108), 1f).apply { marginEnd = dp(6) })
        row1.addView(cardInbox.card, LinearLayout.LayoutParams(0, dp(108), 1f).apply { marginStart = dp(6) })

        row2.addView(cardStarred.card, LinearLayout.LayoutParams(0, dp(108), 1f).apply { marginEnd = dp(6) })
        row2.addView(cardDone.card, LinearLayout.LayoutParams(0, dp(108), 1f).apply { marginStart = dp(6) })

        gridCol.addView(row1, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) })
        gridCol.addView(row2, LinearLayout.LayoutParams(MATCH, WRAP))
        content.addView(gridCol, LinearLayout.LayoutParams(MATCH, WRAP))

        // Заголовок «МОИ СПИСКИ»
        content.addView(
            label("МОИ СПИСКИ", 12.5f, Pal.DIM).apply {
                typeface = Pal.FONT_MEDIUM_BOLD
                letterSpacing = 0.05f
                setPadding(dp(20), dp(22), dp(20), dp(12))
            }
        )

        customListsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        content.addView(customListsContainer, LinearLayout.LayoutParams(MATCH, WRAP))

        return ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(content, FrameLayout.LayoutParams(MATCH, WRAP))
        }
    }

    private fun createSmartCard(
        title: String,
        iconRes: Int,
        accentColor: Int,
        onClick: () -> Unit
    ): SmartCardViews {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundStrokeBg(Pal.CARD, Pal.CARD_STROKE, 1f, 20)
            foreground = ripple()
            isClickable = true
            isFocusable = true
            setPadding(dp(16), dp(14), dp(14), dp(14))
            setOnClickListener { onClick() }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iv = ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(accentColor)
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
        }
        val badge = TextView(this).apply {
            text = "0"
            textSize = 14f
            setTextColor(Pal.TEXT)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(46)
            background = roundBg(accentColor, 14)
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        topRow.addView(iv)
        topRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        topRow.addView(badge, LinearLayout.LayoutParams(WRAP, dp(28)))

        val titleTv = label(title, 17f, Pal.TEXT, bold = true).apply {
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }

        card.addView(topRow, LinearLayout.LayoutParams(MATCH, WRAP))
        card.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        card.addView(titleTv, LinearLayout.LayoutParams(MATCH, WRAP))

        return SmartCardViews(card, badge)
    }

    private fun formatBadgeCount(count: Int): String = if (count > 99) "99+" else count.toString()

    private fun renderFoldersAndDots() {
        val folders = listOf(ListStore.FOLDER_ALL) + listStore.getFolders()
        if (selectedFolder !in folders) selectedFolder = ListStore.FOLDER_ALL

        folderChipsRow.removeAllViews()
        folders.forEachIndexed { index, name ->
            val selected = name == selectedFolder
            val chip = TextView(this).apply {
                text = name
                textSize = 15f
                setTextColor(if (selected) Pal.TEXT else COLOR_CHIP_TEXT)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Pal.FONT_MEDIUM
                gravity = Gravity.CENTER
                minWidth = dp(74)
                background = roundBg(if (selected) Pal.BLUE else Pal.CHIP_BG, 21)
                setPadding(dp(20), dp(9), dp(20), dp(9))
                isClickable = true
                setOnClickListener {
                    if (selectedFolder != name) {
                        selectedFolder = name
                        renderFoldersAndDots()
                        if (hasLoadedHome) {
                            renderCustomLists(lastPlannedItems)
                        } else {
                            reloadHomeData()
                        }
                    }
                }
                if (name != ListStore.FOLDER_ALL) {
                    setOnLongClickListener {
                        PaperModal.confirm(
                            ctx = this@MainActivity,
                            title = "Удалить папку «$name»?",
                            message = "Списки из этой папки сохранятся и перенесутся в другую папку.",
                            confirmText = "Удалить"
                        ) {
                            listStore.deleteFolder(name)
                            if (selectedFolder == name) selectedFolder = ListStore.FOLDER_ALL
                            renderFoldersAndDots()
                            if (hasLoadedHome) {
                                renderCustomLists(lastPlannedItems)
                            } else {
                                reloadHomeData()
                            }
                        }
                        true
                    }
                }
            }
            folderChipsRow.addView(chip, LinearLayout.LayoutParams(WRAP, dp(40)).apply {
                if (index < folders.lastIndex) marginEnd = dp(10)
            })
        }

        // Обновляем цвета 3 предсозданных индикаторных точек без пересоздания View
        val selectedIndex = folders.indexOf(selectedFolder).coerceAtLeast(0)
        val activeDot = when {
            selectedIndex == 0 -> 0
            selectedIndex == folders.lastIndex && folders.size > 2 -> 2
            else -> 1
        }
        for (i in 0 until 3) {
            dotDrawables[i].setColor(if (i == activeDot) Pal.BLUE else Pal.DOT_INACTIVE)
        }
    }

    private fun reloadHomeData() {
        reloadJob?.cancel()
        renderFoldersAndDots()
        reloadJob = uiScope.launch {
            val (counts, allPlanned) = store.homeSnapshot()
            lastPlannedItems = allPlanned
            hasLoadedHome = true

            cardScheduled.badge.text = formatBadgeCount(counts.scheduled)
            cardInbox.badge.text = formatBadgeCount(counts.inbox)
            cardStarred.badge.text = formatBadgeCount(counts.starred)
            cardDone.badge.text = formatBadgeCount(counts.done)

            renderCustomLists(allPlanned)
        }
    }

    private fun renderCustomLists(allPlanned: List<TaskListItem>) {
        val lists = listStore.getLists().let { all ->
            if (selectedFolder == ListStore.FOLDER_ALL) all
            else all.filter { it.folder == selectedFolder }
        }

        val tasksByList = allPlanned.groupBy { it.listId }
        val today = LocalDate.now()
        customListsContainer.removeAllViews()

        if (lists.isEmpty()) {
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = roundStrokeBg(Pal.CARD, Pal.CARD_STROKE, 1f, 20)
                setPadding(dp(20), dp(26), dp(20), dp(26))
            }
            emptyCard.addView(label("В папке «$selectedFolder» пока нет списков", 14.5f, Pal.DIM))
            val addBtn = label("+ Создать список", 14.5f, Pal.BLUE, bold = true).apply {
                setPadding(dp(14), dp(12), dp(14), dp(4))
                setOnClickListener { showCreateListDialog(defaultFolder = selectedFolder) }
            }
            emptyCard.addView(addBtn)
            customListsContainer.addView(emptyCard, LinearLayout.LayoutParams(MATCH, WRAP))
        } else {
            for (customList in lists) {
                val items = tasksByList[customList.id].orEmpty()
                customListsContainer.addView(
                    buildCustomListCard(customList, items, today),
                    LinearLayout.LayoutParams(MATCH, WRAP).apply {
                        bottomMargin = dp(12)
                    }
                )
            }
        }
    }

    private fun buildCustomListCard(customList: CustomList, tasks: List<TaskListItem>, today: LocalDate): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundStrokeBg(Pal.CARD, Pal.CARD_STROKE, 1f, 20)
            foreground = ripple()
            isClickable = true
            isFocusable = true
            setPadding(dp(16), dp(15), dp(14), dp(15))
            setOnClickListener {
                openTaskList(TaskListActivity.MODE_CUSTOM, customList.id, customList.name)
            }
            setOnLongClickListener {
                showCustomListOptions(customList)
                true
            }
        }

        // Круглая цветная иконка слева
        val iconCircle = FrameLayout(this).apply {
            background = circleBg(customList.iconBgColor())
        }
        val emojiTv = TextView(this).apply {
            text = customList.icon
            textSize = 21f
            gravity = Gravity.CENTER
        }
        iconCircle.addView(emojiTv, FrameLayout.LayoutParams(MATCH, MATCH))
        card.addView(iconCircle, LinearLayout.LayoutParams(dp(48), dp(48)))

        // Название и подзаголовок-превью задач
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(10), 0)
        }
        val titleTv = label(customList.name, 17f, Pal.TEXT, bold = true).apply {
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        val subtitleTv = label(buildListSubtitle(tasks, today), 13.5f, Pal.DIM).apply {
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        }
        textCol.addView(titleTv)
        textCol.addView(subtitleTv)
        card.addView(textCol, LinearLayout.LayoutParams(0, WRAP, 1f))

        // Цветной бейдж счётчика справа
        val badge = TextView(this).apply {
            text = formatBadgeCount(tasks.size)
            textSize = 13.5f
            setTextColor(Pal.TEXT)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(46)
            background = roundBg(customList.badgeColor(), 14)
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        card.addView(badge, LinearLayout.LayoutParams(WRAP, dp(28)))

        return card
    }

    private fun buildListSubtitle(tasks: List<TaskListItem>, today: LocalDate): String {
        if (tasks.isEmpty()) return "Нет активных задач"
        val first = tasks.first()
        val rem = first.remindAt
        if (rem != null) {
            val prefix = when (rem.toLocalDate()) {
                today -> "Сегодня "
                today.plusDays(1) -> "Завтра "
                else -> ""
            }
            return "${first.title} · $prefix${FULL_DATE_TIME_FMT.format(rem)}"
        }
        if (tasks.size == 1) {
            val due = first.due
            return if (due != null) {
                val prefix = when (due) {
                    today -> "Сегодня "
                    today.plusDays(1) -> "Завтра "
                    else -> ""
                }
                "${first.title} · $prefix${FULL_DATE_FMT.format(due)}"
            } else {
                first.title
            }
        }
        return tasks.take(2).joinToString(" · ") { it.title }
    }

    private fun showCustomListOptions(customList: CustomList) {
        PaperModal.actions(
            ctx = this,
            title = "${customList.icon} ${customList.name}",
            items = listOf("Открыть список", "Переименовать", "Удалить список")
        ) { which ->
            when (which) {
                0 -> openTaskList(TaskListActivity.MODE_CUSTOM, customList.id, customList.name)
                1 -> PaperModal.input(
                    ctx = this,
                    title = "Переименовать список",
                    hint = "Название списка",
                    initialValue = customList.name
                ) { newName ->
                    val clean = newName.trim()
                    if (clean.isNotEmpty()) {
                        listStore.updateList(customList.copy(name = clean))
                        reloadHomeData()
                    }
                }
                2 -> PaperModal.confirm(
                    ctx = this,
                    title = "Удалить список «${customList.name}»?",
                    message = "Задачи из списка останутся и перенесутся во «Входящие».",
                    confirmText = "Удалить"
                ) {
                    uiScope.launch {
                        store.clearListAssignment(customList.id)
                        listStore.deleteList(customList.id)
                        reloadHomeData()
                    }
                }
            }
        }
    }

    // ==================== TAB 1: CALENDAR ====================

    private fun buildCalendarTab(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        calendarDaysRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }
        val initToday = LocalDate.now()
        calendarDayViews.clear()
        for (offset in -2..11) {
            val initialDate = initToday.plusDays(offset.toLong())
            val bg = roundStrokeBg(Pal.CARD, Pal.CARD_STROKE, 1f, 16)
            val dowTv = label("", 12f, Pal.DIM)
            val numTv = label("", 17f, Pal.TEXT, bold = true).apply {
                setPadding(0, dp(4), 0, 0)
            }
            val dayCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = bg
                setPadding(dp(12), dp(10), dp(12), dp(10))
                isClickable = true
                addView(dowTv)
                addView(numTv)
            }
            val holder = CalendarDayViews(dayCard, bg, dowTv, numTv, initialDate)
            dayCard.setOnClickListener {
                if (selectedCalendarDate != holder.date) {
                    selectedCalendarDate = holder.date
                    val today = LocalDate.now()
                    updateCalendarDaysStrip(today)
                    if (hasLoadedCalendar) {
                        renderCalendarTasks(lastScheduledItems, today)
                    } else {
                        reloadCalendarData()
                    }
                }
            }
            calendarDayViews += holder
            calendarDaysRow.addView(dayCard, LinearLayout.LayoutParams(dp(56), WRAP).apply {
                marginEnd = dp(8)
            })
        }

        val dayScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(calendarDaysRow)
        }
        root.addView(dayScroll, LinearLayout.LayoutParams(MATCH, WRAP))

        calendarDateTitle = label("", 15f, Pal.DIM, bold = true).apply {
            setPadding(dp(20), dp(4), dp(20), dp(10))
        }
        root.addView(calendarDateTitle)

        calendarListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(128))
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(calendarListContainer, FrameLayout.LayoutParams(MATCH, WRAP))
        }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        return root
    }

    private fun updateCalendarDaysStrip(today: LocalDate) {
        val datesChanged = calendarDayRangeStart != today
        if (datesChanged) calendarDayRangeStart = today
        val strokePx = dp(1)

        calendarDayViews.forEachIndexed { idx, holder ->
            if (datesChanged) {
                val date = today.plusDays((idx - 2).toLong())
                holder.date = date
                holder.dowTv.text = DAY_SHORT_FMT.format(date).replaceFirstChar { it.uppercaseChar() }
                holder.numTv.text = DAY_NUM_FMT.format(date)
            }
            val date = holder.date
            val selected = date == selectedCalendarDate
            val isToday = date == today
            when {
                selected -> {
                    holder.bg.setColor(Pal.BLUE)
                    holder.bg.setStroke(0, Color.TRANSPARENT)
                }
                isToday -> {
                    holder.bg.setColor(Pal.CARD)
                    holder.bg.setStroke(strokePx, Pal.BLUE)
                }
                else -> {
                    holder.bg.setColor(Pal.CARD)
                    holder.bg.setStroke(strokePx, Pal.CARD_STROKE)
                }
            }
            holder.dowTv.setTextColor(if (selected) Pal.TEXT else Pal.DIM)
        }

        calendarDateTitle.text = Fmt.dueWord(selectedCalendarDate, today).replaceFirstChar { it.uppercaseChar() } +
            " · " + Fmt.dateFull(selectedCalendarDate)
    }

    private fun reloadCalendarData() {
        reloadJob?.cancel()
        val today = LocalDate.now()
        updateCalendarDaysStrip(today)

        reloadJob = uiScope.launch {
            val scheduled = store.scheduledListItems()
            lastScheduledItems = scheduled
            hasLoadedCalendar = true
            renderCalendarTasks(scheduled, today)
        }
    }

    private fun renderCalendarTasks(scheduled: List<TaskListItem>, today: LocalDate) {
        val forDay = scheduled.filter { it.due == selectedCalendarDate }
        val overdue = scheduled.filter { it.due != null && it.due.isBefore(today) }
        val upcoming = scheduled.filter { it.due != null && it.due.isAfter(selectedCalendarDate) }.take(8)
        val listMap = listStore.getListsById()

        calendarListContainer.removeAllViews()

        if (forDay.isEmpty()) {
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = roundStrokeBg(Pal.CARD, Pal.CARD_STROKE, 1f, 20)
                setPadding(dp(20), dp(24), dp(20), dp(24))
            }
            emptyCard.addView(label("На эту дату задач нет", 15f, Pal.DIM))
            val addBtn = label("+ Запланировать задачу", 14.5f, Pal.BLUE, bold = true).apply {
                setPadding(dp(12), dp(10), dp(12), dp(4))
                setOnClickListener { showQuickAddDialog(presetDate = selectedCalendarDate) }
            }
            emptyCard.addView(addBtn)
            calendarListContainer.addView(emptyCard, LinearLayout.LayoutParams(MATCH, WRAP).apply {
                bottomMargin = dp(18)
            })
        } else {
            forDay.forEach { task ->
                calendarListContainer.addView(
                    buildCompactTaskCard(task, listMap, today),
                    LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) }
                )
            }
        }

        if (overdue.isNotEmpty() && selectedCalendarDate >= today) {
            calendarListContainer.addView(
                label("ПРОСРОЧЕНО", 12.5f, Pal.PINK, bold = true).apply {
                    letterSpacing = 0.05f
                    setPadding(dp(4), dp(14), dp(4), dp(10))
                }
            )
            overdue.forEach { task ->
                calendarListContainer.addView(
                    buildCompactTaskCard(task, listMap, today),
                    LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) }
                )
            }
        }

        if (upcoming.isNotEmpty()) {
            calendarListContainer.addView(
                label("БЛИЖАЙШИЕ", 12.5f, Pal.DIM, bold = true).apply {
                    letterSpacing = 0.05f
                    setPadding(dp(4), dp(14), dp(4), dp(10))
                }
            )
            upcoming.forEach { task ->
                calendarListContainer.addView(
                    buildCompactTaskCard(task, listMap, today),
                    LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) }
                )
            }
        }
    }

    private fun buildCompactTaskCard(
        item: TaskListItem,
        listMap: Map<String, CustomList>,
        today: LocalDate
    ): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundStrokeBg(Pal.CARD, Pal.CARD_STROKE, 1f, 18)
            foreground = ripple()
            isClickable = true
            setPadding(dp(14), dp(12), dp(12), dp(12))
            setOnClickListener {
                startActivity(Intent(this@MainActivity, TaskActivity::class.java).putExtra("id", item.id))
            }
        }

        val chk = ImageView(this).apply {
            setImageResource(R.drawable.ring)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setOnClickListener {
                uiScope.launch {
                    withContext(Dispatchers.IO) { store.complete(item.id) }
                    paperToast("Задача завершена")
                    reloadCalendarData()
                }
            }
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
        }
        col.addView(label(item.title, 16f, Pal.TEXT, bold = true).apply {
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        })
        val metaParts = mutableListOf<String>()
        item.due?.let { metaParts += Fmt.dueWord(it, today) }
        item.remindAt?.let { metaParts += Fmt.reminderShort(it, today) }
        item.listId?.let { listMap[it] }?.let { metaParts += "${it.icon} ${it.name}" }
        if (metaParts.isNotEmpty()) {
            col.addView(label(metaParts.joinToString(" · "), 12.5f, Pal.DIM).apply {
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
        }

        val star = ImageView(this).apply {
            setImageResource(if (item.starred) R.drawable.ic_star_filled else R.drawable.ic_star)
            setColorFilter(if (item.starred) Pal.PINK else Pal.STAR_INACTIVE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            setOnClickListener {
                uiScope.launch {
                    withContext(Dispatchers.IO) { store.toggleStar(item.id) }
                    reloadCalendarData()
                }
            }
        }

        card.addView(chk)
        card.addView(col, LinearLayout.LayoutParams(0, WRAP, 1f))
        card.addView(star)
        return card
    }

    // ==================== TAB 2: MARKDOWN FILES ====================

    private fun buildFilesTab(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        filesFilterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }
        val filterTabs = listOf(
            Folder.PLANNED to "Активные",
            Folder.DONE to "Завершённые",
            Folder.TRASH to "Корзина"
        )
        fileFilterChips.clear()
        filterTabs.forEach { (folder, title) ->
            val bg = roundBg(Pal.CHIP_BG, 20)
            val chip = TextView(this).apply {
                text = title
                textSize = 14f
                setTextColor(COLOR_CHIP_TEXT)
                background = bg
                setPadding(dp(16), dp(8), dp(16), dp(8))
                setOnClickListener {
                    if (selectedFileFolder != folder) {
                        selectedFileFolder = folder
                        reloadFilesData()
                    }
                }
            }
            fileFilterChips += FileFilterChipViews(folder, chip, bg)
            filesFilterRow.addView(chip, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(8) })
        }
        root.addView(filesFilterRow, LinearLayout.LayoutParams(MATCH, WRAP))

        filesAdapter = MarkdownFileAdapter { entry -> showMarkdownPreview(entry) }
        filesRecyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = filesAdapter
            setPadding(dp(16), 0, dp(16), dp(128))
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        filesEmptyView = label("В этой папке пока нет .md файлов", 15f, Pal.DIM).apply {
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(48), dp(20), dp(20))
            visibility = View.GONE
        }

        val listFrame = FrameLayout(this).apply {
            addView(filesRecyclerView, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(filesEmptyView, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }
        root.addView(listFrame, LinearLayout.LayoutParams(MATCH, 0, 1f))
        return root
    }

    private fun updateFileFilterChips() {
        fileFilterChips.forEach { chip ->
            val selected = chip.folder == selectedFileFolder
            chip.view.setTextColor(if (selected) Pal.TEXT else COLOR_CHIP_TEXT)
            chip.view.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            chip.bg.setColor(if (selected) Pal.BLUE else Pal.CHIP_BG)
        }
    }

    private fun reloadFilesData() {
        reloadJob?.cancel()
        updateFileFilterChips()
        val folder = selectedFileFolder

        reloadJob = uiScope.launch {
            val entries = withContext(Dispatchers.IO) {
                store.listMarkdownFiles(folder).map { file ->
                    val title = readMarkdownTitle(file)
                    MarkdownFileEntry(
                        file = file,
                        taskId = file.name.removeSuffix(".md"),
                        previewTitle = title,
                        sizeBytes = file.length(),
                        lastModified = file.lastModified()
                    )
                }
            }
            filesEmptyView.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
            filesAdapter.submit(entries)
        }
    }

    private fun readMarkdownTitle(file: File): String {
        val found = runCatching {
            file.bufferedReader().use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (line.startsWith("# ")) {
                        return@use line
                            .removePrefix("# ")
                            .removePrefix("~~")
                            .removeSuffix("~~")
                            .trim()
                    }
                    line = reader.readLine()
                }
                null
            }
        }.getOrNull()
        return found.orEmpty().ifBlank { file.name }
    }

    private fun showMarkdownPreview(entry: MarkdownFileEntry) {
        previewJob?.cancel()
        previewJob = uiScope.launch {
            val raw = withContext(Dispatchers.IO) {
                runCatching { entry.file.readText() }.getOrElse { "Не удалось прочитать файл" }
            }
            if (isFinishing || isDestroyed) return@launch
            val tv = label(raw, 12.5f, Pal.TEXT, mono = true).apply {
                setPadding(dp(18), dp(8), dp(18), dp(16))
                setLineSpacing(0f, 1.25f)
            }
            val scroll = ScrollView(this@MainActivity).apply { addView(tv) }
            PaperModal.custom(
                ctx = this@MainActivity,
                title = entry.previewTitle,
                contentView = scroll,
                positiveText = if (selectedFileFolder != Folder.TRASH) "Открыть задачу" else "Закрыть",
                cancelText = "Закрыть"
            ) {
                if (selectedFileFolder != Folder.TRASH) {
                    startActivity(Intent(this@MainActivity, TaskActivity::class.java).putExtra("id", entry.taskId))
                }
            }
        }
    }

    private inner class MarkdownFileAdapter(
        private val onClick: (MarkdownFileEntry) -> Unit
    ) : RecyclerView.Adapter<MarkdownFileAdapter.FileVH>() {

        private var items: List<MarkdownFileEntry> = emptyList()

        fun submit(newItems: List<MarkdownFileEntry>) {
            val old = items
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = old.size
                override fun getNewListSize(): Int = newItems.size
                override fun areItemsTheSame(o: Int, n: Int): Boolean = old[o].taskId == newItems[n].taskId
                override fun areContentsTheSame(o: Int, n: Int): Boolean = old[o] == newItems[n]
            })
            items = newItems
            diff.dispatchUpdatesTo(this)
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileVH {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ctx.roundStrokeBg(Pal.CARD, Pal.CARD_STROKE, 1f, 18)
                foreground = ctx.ripple()
                isClickable = true
                setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
                layoutParams = RecyclerView.LayoutParams(MATCH, WRAP).apply {
                    bottomMargin = ctx.dp(10)
                }
            }

            val iconWrap = FrameLayout(ctx).apply {
                background = ctx.circleBg(COLOR_FILE_ICON_BG)
            }
            val iv = ImageView(ctx).apply {
                setImageResource(R.drawable.ic_nav_files)
                setColorFilter(Pal.BLUE)
                setPadding(ctx.dp(10), ctx.dp(10), ctx.dp(10), ctx.dp(10))
            }
            iconWrap.addView(iv, FrameLayout.LayoutParams(MATCH, MATCH))
            card.addView(iconWrap, LinearLayout.LayoutParams(ctx.dp(42), ctx.dp(42)))

            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(14), 0, ctx.dp(8), 0)
            }
            val titleTv = ctx.label("", 15.5f, Pal.TEXT, bold = true).apply {
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            val metaTv = ctx.label("", 12f, Pal.DIM, mono = true).apply {
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, ctx.dp(3), 0, 0)
            }
            col.addView(titleTv)
            col.addView(metaTv)
            card.addView(col, LinearLayout.LayoutParams(0, WRAP, 1f))
            return FileVH(card, titleTv, metaTv)
        }

        override fun onBindViewHolder(holder: FileVH, position: Int) {
            holder.bind(items[position])
        }

        inner class FileVH(
            root: View,
            private val titleTv: TextView,
            private val metaTv: TextView
        ) : RecyclerView.ViewHolder(root) {
            private var current: MarkdownFileEntry? = null

            init {
                root.setOnClickListener { current?.let(onClick) }
            }

            fun bind(entry: MarkdownFileEntry) {
                current = entry
                titleTv.text = entry.previewTitle
                metaTv.text = "${entry.file.name} · ${entry.sizeBytes} B"
            }
        }
    }

    // ==================== TAB 3: PROFILE & SETTINGS ====================

    private fun buildProfileTab(): ScrollView {
        profileContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(128))
        }

        // Карточка профиля (статична — собираем один раз)
        val headerCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundStrokeBg(Pal.CARD, Pal.CARD_STROKE, 1f, 20)
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        val avatar = FrameLayout(this).apply {
            background = circleBg(Pal.BLUE)
        }
        avatar.addView(
            label("ND", 18f, Pal.TEXT, bold = true).apply { gravity = Gravity.CENTER },
            FrameLayout.LayoutParams(MATCH, MATCH)
        )
        headerCard.addView(avatar, LinearLayout.LayoutParams(dp(52), dp(52)))

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        infoCol.addView(label(getString(R.string.app_name), 19f, Pal.TEXT, bold = true))
        infoCol.addView(label("Локальный Markdown + AES-256 бэкап", 13f, Pal.DIM).apply {
            setPadding(0, dp(3), 0, 0)
        })
        headerCard.addView(infoCol, LinearLayout.LayoutParams(0, WRAP, 1f))
        profileContent.addView(headerCard, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            bottomMargin = dp(14)
        })

        // Мини-статистика (обновляем только TextView значений)
        val statsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val (activeTile, activeVal) = buildStatTile("В работе", "0", Pal.BLUE)
        val (doneTile, doneVal) = buildStatTile("Выполнено", "0", Pal.GREEN)
        val (listsTile, listsVal) = buildStatTile("Списков", "0", Pal.ORANGE)
        profileActiveStat = activeVal
        profileDoneStat = doneVal
        profileListsStat = listsVal
        statsRow.addView(activeTile, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = dp(8) })
        statsRow.addView(doneTile, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = dp(8) })
        statsRow.addView(listsTile, LinearLayout.LayoutParams(0, WRAP, 1f))
        profileContent.addView(statsRow, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            bottomMargin = dp(18)
        })

        profileContent.addView(
            label("УПРАВЛЕНИЕ", 12.5f, Pal.DIM, bold = true).apply {
                letterSpacing = 0.05f
                setPadding(dp(4), dp(4), dp(4), dp(10))
            }
        )

        profileContent.addView(buildProfileActionCard(R.drawable.ic_cloud, Pal.BLUE, "Синхронизация и бэкап", "Google Drive и шифрование AES-256") {
            startActivity(Intent(this, SyncActivity::class.java))
        })
        profileContent.addView(buildProfileActionCard(R.drawable.ic_delete, Pal.PINK, "Корзина", "Восстановление удалённых задач") {
            startActivity(Intent(this, TrashActivity::class.java))
        })
        profileContent.addView(buildProfileActionCard(R.drawable.ic_add, Pal.GREEN, "Создать список", "Добавить новый список в «МОИ СПИСКИ»") {
            showCreateListDialog()
        })
        profileContent.addView(buildProfileActionCard(R.drawable.ic_tag, Pal.ORANGE, "Добавить папку", "Новая категория для группировки списков") {
            showCreateFolderDialog()
        })

        return ScrollView(this).apply {
            visibility = View.GONE
            isVerticalScrollBarEnabled = false
            addView(profileContent, FrameLayout.LayoutParams(MATCH, WRAP))
        }
    }

    private fun reloadProfileData() {
        reloadJob?.cancel()
        reloadJob = uiScope.launch {
            val counts = store.homeCounts()
            val listsCount = listStore.getLists().size
            val foldersCount = listStore.getFolders().size

            profileActiveStat.text = counts.planned.toString()
            profileDoneStat.text = counts.done.toString()
            profileListsStat.text = "$listsCount · $foldersCount п."
        }
    }

    private fun buildStatTile(title: String, value: String, accent: Int): Pair<View, TextView> {
        val valueTv = label(value, 18f, accent, bold = true)
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundStrokeBg(Pal.CARD, Pal.CARD_STROKE, 1f, 18)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            addView(valueTv)
            addView(label(title, 12.5f, Pal.DIM).apply { setPadding(0, dp(4), 0, 0) })
        }
        return tile to valueTv
    }

    private fun buildProfileActionCard(
        iconRes: Int,
        tint: Int,
        title: String,
        subtitle: String,
        onClick: () -> Unit
    ): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundStrokeBg(Pal.CARD, Pal.CARD_STROKE, 1f, 18)
            foreground = ripple()
            isClickable = true
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener { onClick() }
        }
        val iv = ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(tint)
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        col.addView(label(title, 16f, Pal.TEXT, bold = true))
        col.addView(label(subtitle, 13f, Pal.DIM).apply { setPadding(0, dp(2), 0, 0) })
        card.addView(iv)
        card.addView(col, LinearLayout.LayoutParams(0, WRAP, 1f))
        return card.apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                bottomMargin = dp(10)
            }
        }
    }

    // ==================== FLOATING FAB & BOTTOM NAV ====================

    private fun buildFab(): FrameLayout {
        val fab = FrameLayout(this).apply {
            background = circleBg(Pal.BLUE)
            elevation = dp(8).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener { showQuickAddDialog() }
        }
        val plus = ImageView(this).apply {
            setImageResource(R.drawable.ic_add)
            setColorFilter(Pal.TEXT)
        }
        fab.addView(plus, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
        return fab
    }

    private fun buildBottomNav(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundStrokeBg(Pal.NAV_BG, Pal.NAV_STROKE, 1f, 32)
            elevation = dp(10).toFloat()
            setPadding(dp(5), dp(5), dp(5), dp(5))
        }

        BottomTab.values().forEach { tab ->
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(dp(4), dp(6), dp(4), dp(6))
                setOnClickListener { selectBottomTab(tab) }
            }
            val iv = ImageView(this).apply {
                setImageResource(tab.iconRes)
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            }
            val tv = label(tab.label, 11f, Pal.DIM).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                isSingleLine = true
                setPadding(0, dp(3), 0, 0)
            }
            col.addView(iv)
            col.addView(tv)
            navTabViews[tab] = NavTabViews(col, iv, tv, roundBg(Pal.NAV_ACTIVE, 28))
            bar.addView(col, LinearLayout.LayoutParams(0, MATCH, 1f))
        }
        return bar
    }

    private fun selectBottomTab(tab: BottomTab, reloadNow: Boolean = true) {
        currentTab = tab
        headerTitleView.text = when (tab) {
            BottomTab.HOME -> getString(R.string.app_name)
            BottomTab.CALENDAR -> "Календарь"
            BottomTab.FILES -> "Файлы"
            BottomTab.PROFILE -> "Профиль"
        }

        homeScroll.visibility = if (tab == BottomTab.HOME) View.VISIBLE else View.GONE
        calendarContainer.visibility = if (tab == BottomTab.CALENDAR) View.VISIBLE else View.GONE
        filesContainer.visibility = if (tab == BottomTab.FILES) View.VISIBLE else View.GONE
        profileContainer.visibility = if (tab == BottomTab.PROFILE) View.VISIBLE else View.GONE

        navTabViews.forEach { (t, views) ->
            val active = t == tab
            views.root.background = if (active) views.activeBg else null
            val color = if (active) Pal.BLUE else Pal.DIM
            views.icon.setColorFilter(color)
            views.label.setTextColor(color)
            views.label.typeface = if (active) Pal.FONT_MEDIUM_BOLD else Typeface.DEFAULT
        }

        if (reloadNow) reloadCurrentTab()
    }

    private fun reloadCurrentTab() {
        if (isSearchOpen) {
            performGlobalSearch(searchInput.text.toString(), debounce = false)
            return
        }
        when (currentTab) {
            BottomTab.HOME -> reloadHomeData()
            BottomTab.CALENDAR -> reloadCalendarData()
            BottomTab.FILES -> reloadFilesData()
            BottomTab.PROFILE -> reloadProfileData()
        }
    }

    // ==================== DIALOGS & NAVIGATION ====================

    private fun openTaskList(mode: String, listId: String?, title: String) {
        startActivity(
            Intent(this, TaskListActivity::class.java).apply {
                putExtra(TaskListActivity.EXTRA_MODE, mode)
                if (listId != null) putExtra(TaskListActivity.EXTRA_LIST_ID, listId)
                putExtra(TaskListActivity.EXTRA_TITLE, title)
            }
        )
    }

    private fun showMainMenu(anchor: View) {
        showPaperMenu(
            anchor,
            listOf(
                PaperMenuItem("Новый список", R.drawable.ic_add) { showCreateListDialog() },
                PaperMenuItem("Новая папка", R.drawable.ic_tag, isDividerAfter = true) { showCreateFolderDialog() },
                PaperMenuItem("Корзина", R.drawable.ic_delete, isDividerAfter = true) {
                    startActivity(Intent(this, TrashActivity::class.java))
                },
                PaperMenuItem("Синхронизация и бэкап", R.drawable.ic_cloud) {
                    startActivity(Intent(this, SyncActivity::class.java))
                }
            )
        )
    }

    private fun showQuickAddDialog(presetDate: LocalDate? = null) {
        val lists = listStore.getLists()
        var chosenListId: String? = null
        var chosenDue: LocalDate? = presetDate

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(14))
        }

        val titleEdit = EditText(this).apply {
            hint = "Что нужно сделать?"
            setTextColor(Pal.TEXT)
            setHintTextColor(Pal.SYNTAX)
            textSize = 16f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = roundStrokeBg(Pal.BG, Pal.DIVIDER, 1f, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        body.addView(titleEdit, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            bottomMargin = dp(12)
        })

        // Выбор списка (горизонтальные чипы)
        body.addView(label("Список", 12.5f, Pal.DIM).apply { setPadding(0, 0, 0, dp(6)) })
        val listRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun rebuildListChips() {
            listRow.removeAllViews()
            val options: List<Pair<String?, String>> = listOf(null to "Входящие") + lists.map { it.id to "${it.icon} ${it.name}" }
            options.forEach { (id, labelTxt) ->
                val active = chosenListId == id
                val chip = label(labelTxt, 13f, if (active) Pal.TEXT else Pal.DIM, bold = active).apply {
                    background = roundBg(if (active) Pal.BLUE else Pal.BG, 14)
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    setOnClickListener {
                        chosenListId = id
                        rebuildListChips()
                    }
                }
                listRow.addView(chip, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(6) })
            }
        }
        rebuildListChips()
        body.addView(
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(listRow)
            },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) }
        )

        // Быстрый выбор срока
        val dateRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun rebuildDateChips() {
            dateRow.removeAllViews()
            val today = LocalDate.now()
            val opts = listOf(
                null to "Без срока",
                today to "Сегодня",
                today.plusDays(1) to "Завтра"
            )
            opts.forEach { (d, txt) ->
                val active = chosenDue == d
                val chip = label(txt, 13f, if (active) Pal.TEXT else Pal.DIM, bold = active).apply {
                    background = roundBg(if (active) Pal.BLUE else Pal.BG, 14)
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    setOnClickListener {
                        chosenDue = d
                        rebuildDateChips()
                    }
                }
                dateRow.addView(chip, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(6) })
            }
        }
        rebuildDateChips()
        body.addView(dateRow, LinearLayout.LayoutParams(MATCH, WRAP))

        PaperModal.custom(
            ctx = this,
            title = "Новая задача",
            contentView = body,
            positiveText = "Создать",
            cancelText = "Отмена",
            neutralText = "+ Список",
            onNeutral = { showCreateListDialog() }
        ) {
            val txt = titleEdit.text.toString().trim()
            if (txt.isEmpty()) return@custom
            uiScope.launch {
                withContext(Dispatchers.IO) {
                    store.create(txt, due = chosenDue, listId = chosenListId)
                }
                paperToast("Задача добавлена")
                reloadCurrentTab()
            }
        }
    }

    private fun showCreateListDialog(defaultFolder: String? = null) {
        val folders = listStore.getFolders()
        var chosenFolder = defaultFolder?.takeIf { it != ListStore.FOLDER_ALL && it in folders }
            ?: folders.firstOrNull()
            ?: "Работа"
        var chosenIcon = ListStore.ICON_PRESETS.first()
        var chosenColorIdx = 0

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(14))
        }

        val nameEdit = EditText(this).apply {
            hint = "Название списка"
            setTextColor(Pal.TEXT)
            setHintTextColor(Pal.SYNTAX)
            textSize = 15.5f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = roundStrokeBg(Pal.BG, Pal.DIVIDER, 1f, 12)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        body.addView(nameEdit, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) })

        // Папка
        body.addView(label("Папка", 12.5f, Pal.DIM).apply { setPadding(0, 0, 0, dp(6)) })
        val folderRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun rebuildFolders() {
            folderRow.removeAllViews()
            folders.forEach { f ->
                val active = f == chosenFolder
                val chip = label(f, 13f, if (active) Pal.TEXT else Pal.DIM, bold = active).apply {
                    background = roundBg(if (active) Pal.BLUE else Pal.BG, 14)
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    setOnClickListener {
                        chosenFolder = f
                        rebuildFolders()
                    }
                }
                folderRow.addView(chip, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(6) })
            }
        }
        rebuildFolders()
        body.addView(
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(folderRow)
            },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) }
        )

        // Иконка
        body.addView(label("Иконка", 12.5f, Pal.DIM).apply { setPadding(0, 0, 0, dp(6)) })
        val iconRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun rebuildIcons() {
            iconRow.removeAllViews()
            ListStore.ICON_PRESETS.forEach { em ->
                val active = em == chosenIcon
                val tv = TextView(this).apply {
                    text = em
                    textSize = 20f
                    gravity = Gravity.CENTER
                    background = if (active) roundStrokeBg(Pal.NAV_ACTIVE, Pal.BLUE, 1.5f, 12) else roundBg(Pal.BG, 12)
                    setOnClickListener {
                        chosenIcon = em
                        rebuildIcons()
                    }
                }
                iconRow.addView(tv, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(6) })
            }
        }
        rebuildIcons()
        body.addView(
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(iconRow)
            },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) }
        )

        // Цвет счётчика
        body.addView(label("Цвет", 12.5f, Pal.DIM).apply { setPadding(0, 0, 0, dp(6)) })
        val colorRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun rebuildColors() {
            colorRow.removeAllViews()
            ListStore.COLOR_PRESETS.forEachIndexed { idx, pair ->
                val active = idx == chosenColorIdx
                val c = Color.parseColor(pair.first)
                val dot = View(this).apply {
                    background = if (active) roundStrokeBg(c, Pal.TEXT, 2f, 16) else circleBg(c)
                    setOnClickListener {
                        chosenColorIdx = idx
                        rebuildColors()
                    }
                }
                colorRow.addView(dot, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(8) })
            }
        }
        rebuildColors()
        body.addView(
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(colorRow)
            },
            LinearLayout.LayoutParams(MATCH, WRAP)
        )

        PaperModal.custom(
            ctx = this,
            title = "Новый список",
            contentView = body,
            positiveText = "Создать",
            cancelText = "Отмена"
        ) {
            val clean = nameEdit.text.toString().trim()
            if (clean.isEmpty()) return@custom
            listStore.addList(clean, chosenIcon, chosenColorIdx, chosenFolder)
            paperToast("Список «$clean» создан")
            reloadCurrentTab()
        }
    }

    private fun showCreateFolderDialog() {
        PaperModal.input(
            ctx = this,
            title = "Новая папка",
            hint = "Например: Учёба или Финансы",
            saveText = "Создать"
        ) { name ->
            if (listStore.addFolder(name)) {
                paperToast("Папка «${name.trim()}» добавлена")
                reloadCurrentTab()
            } else {
                paperToast("Введите уникальное название папки")
            }
        }
    }
}

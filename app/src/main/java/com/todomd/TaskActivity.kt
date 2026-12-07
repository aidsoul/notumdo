package com.todomd

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.todomd.data.TaskEntity
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * Экран просмотра и редактирования задачи: карточка задачи, срок/повтор, описание,
 * подзадачи с градиентным прогресс-баром и блок вложений.
 */
class TaskActivity : Activity() {
    companion object {
        private const val REQ_NOTIF_PERM = 101
        private const val REQ_PICK_ATTACHMENT = 402
        private val WHITESPACE_REGEX = Regex("""\s{2,}""")

        private val thumbCache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(
            ((Runtime.getRuntime().maxMemory() / 1024L).toInt() / 16).coerceIn(2048, 8192)
        ) {
            override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
        }
    }

    private lateinit var store: Store
    private lateinit var listStore: ListStore
    private lateinit var task: Task
    private var folder = Folder.PLANNED
    private var saved = false
    private var skipSave = false
    private var noteExpanded = false

    // Header
    private lateinit var headerSubtitle: TextView

    // Main card
    private lateinit var kickerView: TextView
    private lateinit var completeBadge: FrameLayout
    private lateinit var completeGlyph: ImageView
    private lateinit var titleEdit: EditText
    private lateinit var noteEdit: EditText
    private lateinit var addNoteTile: LinearLayout
    private lateinit var dueTileText: TextView
    private lateinit var repeatTileText: TextView
    private lateinit var tagsRow: FlowRow
    private lateinit var completedInfoView: TextView

    // Subtasks
    private lateinit var stepsCountView: TextView
    private lateinit var progressTrack: FrameLayout
    private lateinit var progressFill: View
    private lateinit var stepsBox: LinearLayout

    // Attachments
    private lateinit var attachmentsRow: LinearLayout

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val stepViews = mutableListOf<Pair<Step, EditText>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupSystemBars(Pal.DETAIL_HEADER)
        store = Store.get(this)
        listStore = ListStore.get(this)

        val taskId = savedInstanceState?.getString("task_id") ?: intent.getStringExtra("id")
        val found = taskId?.let { store.find(it) }
        if (found != null) {
            task = found.first
            folder = found.second
            saved = true
        } else {
            task = Task(taskId ?: newId(), "")
            if (intent.getBooleanExtra("today", false)) task.due = LocalDate.now()
            if (intent.getBooleanExtra("starred", false)) task.starred = true
            intent.getStringExtra("list_id")?.takeIf { it.isNotBlank() }?.let { task.listId = it }
        }

        savedInstanceState?.let { bundle ->
            bundle.getString("draft_title")?.let { task.title = it }
            bundle.getString("draft_note")?.let { task.note = it }
            if (found == null) {
                bundle.getString("draft_due")?.let {
                    task.due = runCatching { LocalDate.parse(it) }.getOrNull()
                }
                bundle.getString("draft_remind")?.let {
                    task.remindAt = runCatching { LocalDateTime.parse(it) }.getOrNull()
                }
            }
            saved = bundle.getBoolean("saved", saved)
            noteExpanded = bundle.getBoolean("note_expanded", task.note.isNotBlank())
            val stepsText = bundle.getStringArrayList("steps_text")
            val stepsDone = bundle.getBooleanArray("steps_done")
            if (stepsText != null && stepsDone != null && found == null) {
                task.steps.clear()
                for (i in stepsText.indices) {
                    task.steps.add(Step(stepsText[i], stepsDone.getOrElse(i) { false }))
                }
            }
            if (found == null) {
                bundle.getString("draft_attachments")?.let { rawAtt ->
                    task.attachments.clear()
                    task.attachments.addAll(TaskEntity.parseAttachments(rawAtt))
                }
            }
        }
        if (task.note.isNotBlank()) noteExpanded = true

        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                (if (saved) 0 else WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Pal.DETAIL_BG)
            fitsSystemWindows = true
        }

        root.addView(buildHeader(), LinearLayout.LayoutParams(MATCH, WRAP))

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(32))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))

        content.addView(buildMainCard(), LinearLayout.LayoutParams(MATCH, WRAP).apply {
            setMargins(dp(18), dp(20), dp(18), 0)
        })
        content.addView(buildSubtasksSection(), LinearLayout.LayoutParams(MATCH, WRAP).apply {
            setMargins(dp(20), dp(26), dp(20), 0)
        })
        content.addView(buildAttachmentsSection(), LinearLayout.LayoutParams(MATCH, WRAP).apply {
            setMargins(dp(20), dp(26), dp(20), 0)
        })

        // Populate existing steps
        for (s in task.steps) addStepRow(s, false)

        setContentView(root)
        refreshAll()
        renderAttachments()
        if (!saved) titleEdit.requestFocus()
    }

    private fun buildHeader(): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Pal.DETAIL_HEADER)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
        }

        val backBtn = FrameLayout(this).apply {
            background = circleBg(Color.parseColor("#242836"))
            isClickable = true
            isFocusable = true
            setOnClickListener { finish() }
        }
        backBtn.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_back)
                setColorFilter(Pal.TEXT)
            },
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        )
        row.addView(backBtn, LinearLayout.LayoutParams(dp(40), dp(40)))

        val titleStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { pickList() }
        }
        val titleTv = TextView(this).apply {
            text = "Задача"
            textSize = 18f
            setTextColor(Pal.TEXT)
            typeface = Typeface.DEFAULT_BOLD
        }
        headerSubtitle = TextView(this).apply {
            text = "Входящие"
            textSize = 13.5f
            setTextColor(Color.parseColor("#8C93AA"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleStack.addView(titleTv)
        titleStack.addView(headerSubtitle, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            topMargin = dp(1)
        })
        row.addView(titleStack, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
            marginStart = dp(14)
            marginEnd = dp(10)
        })

        val moreBtn = FrameLayout(this).apply {
            background = circleBg(Color.parseColor("#242836"))
            isClickable = true
            isFocusable = true
            setOnClickListener { showOptionsMenu(it) }
        }
        moreBtn.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_more)
                setColorFilter(Pal.TEXT)
            },
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        )
        row.addView(moreBtn, LinearLayout.LayoutParams(dp(40), dp(40)))

        wrap.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        wrap.addView(
            View(this).apply { setBackgroundColor(Pal.DETAIL_HEADER_STROKE) },
            LinearLayout.LayoutParams(MATCH, dp(1))
        )
        return wrap
    }

    private fun buildMainCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundStrokeBg(Pal.DETAIL_CARD, Pal.DETAIL_CARD_STROKE, 1f, 24)
            setPadding(dp(20), dp(18), dp(20), dp(20))
        }

        // Top kicker row: "ЗАДАЧА · 1 ДЕКАБРЯ" + completion circle
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        kickerView = TextView(this).apply {
            textSize = 12f
            setTextColor(Pal.DETAIL_ACCENT)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.06f
        }
        completeBadge = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { onTitleCheck() }
        }
        completeGlyph = ImageView(this).apply {
            setImageResource(R.drawable.ic_check)
            setColorFilter(Pal.TEXT)
            visibility = View.GONE
        }
        completeBadge.addView(completeGlyph, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))

        topRow.addView(kickerView, LinearLayout.LayoutParams(0, WRAP, 1f))
        topRow.addView(completeBadge, LinearLayout.LayoutParams(dp(26), dp(26)))
        card.addView(topRow, LinearLayout.LayoutParams(MATCH, WRAP))

        // Task title
        titleEdit = EditText(this).apply {
            setText(task.title)
            hint = "Название задачи"
            setTextColor(Pal.TEXT)
            setHintTextColor(Color.parseColor("#656C82"))
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            background = null
            setLineSpacing(0f, 1.15f)
            setPadding(0, dp(10), 0, dp(4))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        card.addView(titleEdit, LinearLayout.LayoutParams(MATCH, WRAP))

        // Task description / note
        noteEdit = EditText(this).apply {
            setText(task.note)
            hint = "Опишите детали, шаги или заметки..."
            setTextColor(Color.parseColor("#A4AAC0"))
            setHintTextColor(Color.parseColor("#68708A"))
            textSize = 15f
            background = null
            gravity = Gravity.TOP
            setLineSpacing(0f, 1.3f)
            setPadding(0, dp(6), 0, dp(4))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            visibility = if (noteExpanded) View.VISIBLE else View.GONE
        }
        card.addView(noteEdit, LinearLayout.LayoutParams(MATCH, WRAP))

        // Two side-by-side rounded tiles: [🕒 Сегодня]  [↻ Повтор]
        val tilesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        dueTileText = TextView(this).apply {
            textSize = 14.5f
            setTextColor(Color.parseColor("#D6DCF0"))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val dueTile = makeActionTile(R.drawable.ic_clock, dueTileText) { openDueSheet() }

        repeatTileText = TextView(this).apply {
            textSize = 14.5f
            setTextColor(Color.parseColor("#D6DCF0"))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val repeatTile = makeActionTile(R.drawable.ic_repeat, repeatTileText) { openRepeatPicker() }

        tilesRow.addView(dueTile, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(10) })
        tilesRow.addView(repeatTile, LinearLayout.LayoutParams(0, dp(46), 1f))
        card.addView(tilesRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(18) })

        // "+ Добавить описание" tile
        addNoteTile = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg(Pal.DETAIL_TILE_SUBTLE, 14)
            setPadding(dp(16), 0, dp(16), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                noteExpanded = true
                noteEdit.visibility = View.VISIBLE
                visibility = View.GONE
                noteEdit.requestFocus()
                showKeyboard(noteEdit)
            }
        }
        val plusIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_add)
            setColorFilter(Color.parseColor("#9DA5BF"))
        }
        val addNoteLabel = TextView(this).apply {
            text = "Добавить описание"
            textSize = 15f
            setTextColor(Color.parseColor("#9DA5BF"))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        addNoteTile.addView(plusIcon, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
        addNoteTile.addView(addNoteLabel, LinearLayout.LayoutParams(WRAP, WRAP))
        card.addView(addNoteTile, LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = dp(12) })

        // Tags row (compact, only visible when tags exist)
        tagsRow = FlowRow(this, hGapDp = 6, vGapDp = 6).apply {
            visibility = View.GONE
        }
        card.addView(tagsRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })

        // Completed info pill (when completed)
        completedInfoView = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Pal.GREEN_FILL)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = roundBg(Pal.GREEN_TINT_BG, 10)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
        }
        card.addView(completedInfoView, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(12) })

        return card
    }

    private fun makeActionTile(iconRes: Int, labelView: TextView, onClick: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg(Pal.DETAIL_TILE, 14)
            setPadding(dp(14), 0, dp(12), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            val iv = ImageView(this@TaskActivity).apply {
                setImageResource(iconRes)
                setColorFilter(Color.parseColor("#B5BDD8"))
            }
            addView(iv, LinearLayout.LayoutParams(dp(17), dp(17)).apply { marginEnd = dp(8) })
            addView(labelView, LinearLayout.LayoutParams(0, WRAP, 1f))
        }

    private fun buildSubtasksSection(): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Подзадачи"
            textSize = 19f
            setTextColor(Pal.TEXT)
            typeface = Typeface.DEFAULT_BOLD
        }
        stepsCountView = TextView(this).apply {
            text = "0 из 0"
            textSize = 14f
            setTextColor(Pal.DETAIL_ACCENT)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        headRow.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
        headRow.addView(stepsCountView)
        section.addView(headRow, LinearLayout.LayoutParams(MATCH, WRAP))

        // Gradient progress bar
        progressTrack = FrameLayout(this).apply {
            background = roundBg(Color.parseColor("#272B3B"), 4)
            addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                if ((right - left) != (oldRight - oldLeft)) {
                    updateSubtaskProgress()
                }
            }
        }
        progressFill = View(this).apply {
            background = gradientRoundBg(Pal.DETAIL_PROG_START, Pal.DETAIL_PROG_END, 4)
        }
        progressTrack.addView(progressFill, FrameLayout.LayoutParams(0, MATCH))
        section.addView(progressTrack, LinearLayout.LayoutParams(MATCH, dp(8)).apply {
            topMargin = dp(12)
        })

        stepsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        section.addView(stepsBox, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            topMargin = dp(14)
        })

        // "+ Добавить подзадачу" full-width dark button
        val addStepBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundStrokeBg(Pal.DETAIL_CARD, Color.parseColor("#2B3043"), 1f, 16)
            setPadding(dp(18), 0, dp(18), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { addNewStep() }
        }
        addStepBtn.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_add)
                setColorFilter(Color.parseColor("#98A7FF"))
            },
            LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) }
        )
        addStepBtn.addView(
            TextView(this).apply {
                text = "Добавить подзадачу"
                textSize = 15.5f
                setTextColor(Color.parseColor("#98A7FF"))
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
            LinearLayout.LayoutParams(WRAP, WRAP)
        )
        section.addView(addStepBtn, LinearLayout.LayoutParams(MATCH, dp(52)).apply {
            topMargin = dp(12)
        })

        return section
    }

    private fun buildAttachmentsSection(): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Вложения"
            textSize = 19f
            setTextColor(Pal.TEXT)
            typeface = Typeface.DEFAULT_BOLD
        }
        val attachBtn = TextView(this).apply {
            text = "+ Прикрепить"
            textSize = 14f
            setTextColor(Pal.DETAIL_ACCENT)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(8), dp(4), dp(4), dp(4))
            background = ripple()
            isClickable = true
            isFocusable = true
            setOnClickListener { launchAttachmentPicker() }
        }
        headRow.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
        headRow.addView(attachBtn)
        section.addView(headRow, LinearLayout.LayoutParams(MATCH, WRAP))

        attachmentsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(attachmentsRow)
        }
        section.addView(scroll, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            topMargin = dp(14)
        })

        return section
    }

    private fun refreshAll() {
        val isDone = task.completed != null || folder == Folder.DONE

        // Header subtitle: Избранное / Custom List / Входящие
        val currentList = listStore.findList(task.listId)
        headerSubtitle.text = when {
            task.starred && currentList != null -> "Избранное · ${currentList.name}"
            task.starred -> "Избранное"
            currentList != null -> "${currentList.icon} ${currentList.name}"
            else -> "Входящие"
        }

        // Card kicker
        val refDate = task.due ?: task.created.toLocalDate()
        kickerView.text = "ЗАДАЧА · ${Fmt.dayMonthUpper(refDate)}"

        // Completion toggle ring
        if (isDone) {
            completeBadge.background = circleBg(Pal.DETAIL_CHECK_FILL)
            completeGlyph.visibility = View.VISIBLE
        } else {
            val ringCol = if (task.starred) Pal.PINK else Pal.DETAIL_RING
            completeBadge.background = ringCircleBg(ringCol, 1.8f)
            completeGlyph.visibility = View.GONE
        }

        titleEdit.setTextColor(if (isDone) Pal.DONE else Pal.TEXT)
        titleEdit.strike(isDone)

        val showNote = noteExpanded || noteEdit.text.isNotBlank()
        noteEdit.visibility = if (showNote) View.VISIBLE else View.GONE
        addNoteTile.visibility = if (showNote) View.GONE else View.VISIBLE

        dueTileText.text = Fmt.dueChipLabel(task.due, task.remindAt)
        dueTileText.setTextColor(
            if (task.due != null || task.remindAt != null) Pal.TEXT else Color.parseColor("#B5BDD8")
        )

        val rep = task.repeat
        repeatTileText.text = if (rep != null) Fmt.repeat(rep) else "Повтор"
        repeatTileText.setTextColor(if (rep != null) Pal.TEXT else Color.parseColor("#B5BDD8"))

        // Tags
        val tags = Tags.extract(titleEdit.text.toString(), noteEdit.text.toString())
        tagsRow.removeAllViews()
        if (tags.isNotEmpty()) {
            tagsRow.visibility = View.VISIBLE
            for (tag in tags) {
                tagsRow.addView(
                    TextView(this).apply {
                        text = "#$tag"
                        textSize = 12.5f
                        setTextColor(Pal.DETAIL_ACCENT)
                        background = roundBg(Pal.DETAIL_TILE, 9)
                        setPadding(dp(10), dp(4), dp(10), dp(4))
                        setOnClickListener { pickTags() }
                    }
                )
            }
        } else {
            tagsRow.visibility = View.GONE
        }

        // Completed info
        val c = task.completed
        if (c != null) {
            completedInfoView.visibility = View.VISIBLE
            completedInfoView.text = "Выполнено · ${Fmt.dateTime(c)}"
        } else {
            completedInfoView.visibility = View.GONE
        }

        updateSubtaskProgress()
    }

    private fun updateSubtaskProgress() {
        val total = stepViews.size
        val done = stepViews.count { it.first.done }
        stepsCountView.text = "$done из $total"
        val ratio = if (total == 0) 0f else (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        val applyWidth = {
            val trackW = progressTrack.width
            if (trackW > 0) {
                val fillW = if (done == 0) 0 else (trackW * ratio).toInt().coerceAtLeast(dp(12))
                val lp = progressFill.layoutParams
                lp.width = fillW
                progressFill.layoutParams = lp
                progressFill.visibility = if (fillW > 0) View.VISIBLE else View.GONE
            }
        }
        if (progressTrack.width > 0) applyWidth() else progressTrack.post(applyWidth)
    }

    private fun renderAttachments() {
        attachmentsRow.removeAllViews()
        if (task.attachments.isEmpty()) {
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundStrokeBg(Pal.ATT_CARD_BG, Pal.ATT_CARD_STROKE, 1f, 16)
                setPadding(dp(14), dp(14), dp(18), dp(14))
                isClickable = true
                isFocusable = true
                setOnClickListener { launchAttachmentPicker() }
            }
            emptyCard.addView(
                ImageView(this).apply {
                    setImageResource(R.drawable.ic_attach)
                    setColorFilter(Pal.DETAIL_ACCENT)
                },
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) }
            )
            emptyCard.addView(
                TextView(this).apply {
                    text = "Добавить фото или документ"
                    textSize = 14f
                    setTextColor(Color.parseColor("#9DA5BF"))
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                }
            )
            attachmentsRow.addView(emptyCard)
            return
        }

        for (att in task.attachments) {
            attachmentsRow.addView(buildAttachmentCard(att))
        }
    }

    private fun buildAttachmentCard(att: TaskAttachment): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundStrokeBg(Pal.ATT_CARD_BG, Pal.ATT_CARD_STROKE, 1f, 16)
            setPadding(dp(10), dp(10), dp(16), dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { showAttachmentPreview(att) }
            layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply {
                marginEnd = dp(12)
            }
        }

        val thumbContainer = FrameLayout(this).apply {
            background = roundBg(Pal.ATT_THUMB_BG, 11)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(11).toFloat())
                }
            }
        }
        val thumbImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        val thumbGlyph = ImageView(this).apply {
            setImageResource(if (att.isImage) R.drawable.ic_photo else R.drawable.ic_doc)
            setColorFilter(Color.parseColor("#23293E"))
        }
        thumbContainer.addView(thumbGlyph, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        thumbContainer.addView(thumbImage, FrameLayout.LayoutParams(MATCH, MATCH))

        if (att.isImage) {
            val targetPx = dp(64)
            val cacheKey = "${att.uri}|$targetPx"
            val cached = thumbCache.get(cacheKey)
            if (cached != null && !cached.isRecycled) {
                thumbImage.setImageBitmap(cached)
                thumbImage.visibility = View.VISIBLE
                thumbGlyph.visibility = View.GONE
            } else {
                uiScope.launch {
                    val bmp = withContext(Dispatchers.IO) {
                        val file = store.resolveAttachmentFile(att.uri) ?: return@withContext null
                        decodeSampledBitmap(file, targetPx, targetPx)?.also {
                            thumbCache.put(cacheKey, it)
                        }
                    }
                    if (bmp != null) {
                        thumbImage.setImageBitmap(bmp)
                        thumbImage.visibility = View.VISIBLE
                        thumbGlyph.visibility = View.GONE
                    }
                }
            }
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleText = TextView(this).apply {
            text = att.name
            textSize = 14.5f
            setTextColor(Pal.TEXT)
            typeface = Pal.FONT_MEDIUM
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(116)
        }
        val subText = TextView(this).apply {
            text = when {
                att.sizeBytes > 0L -> Fmt.fileSize(att.sizeBytes)
                att.isPdf -> "Документ"
                else -> "Файл"
            }
            textSize = 13f
            setTextColor(Color.parseColor("#8B92A9"))
            maxLines = 1
        }
        textCol.addView(titleText)
        textCol.addView(subText, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(2) })

        card.addView(thumbContainer, LinearLayout.LayoutParams(dp(44), dp(44)))
        card.addView(textCol, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(12) })
        return card
    }

    private fun showAttachmentPreview(att: TaskAttachment) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(14))
        }
        var previewImg: ImageView? = null
        if (att.isImage) {
            previewImg = ImageView(this).apply {
                adjustViewBounds = true
                maxHeight = dp(320)
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = roundBg(Pal.DETAIL_BG, 12)
                visibility = View.GONE
            }
            box.addView(previewImg, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) })
        }
        val baseMeta = buildString {
            append(if (att.isImage) "Изображение" else if (att.isPdf) "PDF-документ" else "Файл")
            if (att.sizeBytes > 0L) append(" · ${Fmt.fileSize(att.sizeBytes)}")
        }
        val metaTv = label(baseMeta, 14f, Pal.DIM)
        box.addView(metaTv)

        uiScope.launch {
            val (exists, bmp) = withContext(Dispatchers.IO) {
                val file = store.resolveAttachmentFile(att.uri)
                if (file == null) {
                    false to null
                } else {
                    val decoded = if (att.isImage) decodeSampledBitmap(file, 900, 900) else null
                    true to decoded
                }
            }
            if (!exists) {
                metaTv.text = "$baseMeta\nФайл не найден на устройстве"
            } else if (bmp != null && previewImg != null) {
                previewImg.setImageBitmap(bmp)
                previewImg.visibility = View.VISIBLE
            }
        }

        PaperModal.custom(
            ctx = this,
            title = att.name,
            contentView = box,
            positiveText = "Закрыть",
            cancelText = "",
            neutralText = "Удалить",
            onNeutral = {
                task.attachments.remove(att)
                uiScope.launch(Dispatchers.IO) { store.deleteAttachmentFile(att.uri) }
                renderAttachments()
                paperToast("Вложение удалено")
            },
            onPositive = {}
        )
    }

    private fun decodeSampledBitmap(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            var inSampleSize = 1
            val (h, w) = opts.outHeight to opts.outWidth
            if (h > reqHeight || w > reqWidth) {
                val halfH = h / 2
                val halfW = w / 2
                while ((halfH / inSampleSize) >= reqHeight && (halfW / inSampleSize) >= reqWidth) {
                    inSampleSize *= 2
                }
            }
            val decodeOpts = BitmapFactory.Options().apply { this.inSampleSize = inSampleSize }
            BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
        }.getOrNull()
    }

    // ---------- Действия и меню ----------

    private fun showOptionsMenu(anchor: View) {
        val isDone = task.completed != null || folder == Folder.DONE
        val items = mutableListOf(
            PaperMenuItem(
                title = if (isDone) "Вернуть в активные" else "Завершить задачу",
                iconRes = R.drawable.ic_check
            ) { onTitleCheck() },
            PaperMenuItem(
                title = if (task.starred) "Убрать из избранного" else "Добавить в избранное",
                iconRes = if (task.starred) R.drawable.ic_star_filled else R.drawable.ic_star
            ) {
                task.starred = !task.starred
                refreshAll()
            },
            PaperMenuItem("Список / папка", R.drawable.ic_inbox) { pickList() },
            PaperMenuItem("Напоминание", R.drawable.ic_alarm) { pickRemind() },
            PaperMenuItem("Теги", R.drawable.ic_tag, isDividerAfter = true) { pickTags() },
            PaperMenuItem("Удалить в корзину", R.drawable.ic_delete) { deleteTask() }
        )
        showPaperMenu(anchor, items)
    }

    private fun openDueSheet() {
        val options = mutableListOf("Сегодня", "Завтра", "Выбрать дату…", "Время напоминания…")
        if (task.due != null || task.remindAt != null) options.add("Убрать срок и напоминание")
        PaperModal.actions(
            ctx = this,
            title = "Срок выполнения",
            items = options
        ) { which ->
            when (which) {
                0 -> {
                    task.due = LocalDate.now()
                    refreshAll()
                }
                1 -> {
                    task.due = LocalDate.now().plusDays(1)
                    refreshAll()
                }
                2 -> pickDue()
                3 -> pickRemind()
                4 -> {
                    task.due = null
                    task.remindAt = null
                    task.repeat = null
                    refreshAll()
                }
            }
        }
    }

    private fun openRepeatPicker() {
        RepeatDialog.show(this, task.repeat, task.due ?: LocalDate.now()) { r ->
            task.repeat = r
            if (r != null && task.due == null) task.due = LocalDate.now()
            refreshAll()
        }
    }

    private fun pickList() {
        val lists = listStore.getLists()
        val labels = listOf("📥 Входящие") + lists.map { "${it.icon} ${it.name}" }
        PaperModal.actions(
            ctx = this,
            title = "Выберите список",
            items = labels
        ) { which ->
            task.listId = if (which == 0) null else lists[which - 1].id
            refreshAll()
        }
    }

    private fun pickDue() {
        PaperModal.pickDate(this, task.due ?: LocalDate.now()) { picked ->
            task.due = picked
            refreshAll()
        }
    }

    private fun pickRemind() {
        val baseDate = task.remindAt?.toLocalDate() ?: task.due ?: LocalDate.now()
        val baseTime = task.remindAt?.toLocalTime() ?: LocalTime.now().plusHours(1).withMinute(0)
        PaperModal.pickDate(this, baseDate) { pickedDate ->
            PaperModal.pickTime(this, baseTime) { pickedTime ->
                if (task.due == null) task.due = pickedDate
                task.remindAt = LocalDateTime.of(pickedDate, pickedTime)
                refreshAll()
                ensureNotificationPermission()
            }
        }
    }

    private fun launchAttachmentPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_ATTACHMENT)
        }.onFailure {
            paperToast("Не удалось открыть выбор файла")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_ATTACHMENT && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            uiScope.launch {
                val att = withContext(Dispatchers.IO) { store.importAttachment(uri) }
                if (att != null) {
                    task.attachments.add(att)
                    renderAttachments()
                    paperToast("Прикреплено: ${att.name}")
                } else {
                    paperToast("Файл слишком большой (макс. 25 МБ) или недоступен")
                }
            }
        }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF_PERM)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF_PERM &&
            grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED
        ) {
            paperToast("Разрешите уведомления в настройках, чтобы получать напоминания", isLong = true)
        }
    }

    private fun pickTags() {
        uiScope.launch {
            val knownTags = store.allTags()
            val currentTags = Tags.extract(titleEdit.text.toString(), noteEdit.text.toString()).toMutableSet()
            val allOptions = (knownTags + currentTags).distinct().sorted()
            val checked = BooleanArray(allOptions.size) { i -> allOptions[i] in currentTags }
            val labels = allOptions.map { "#$it" }

            PaperModal.multiChoice(
                ctx = this@TaskActivity,
                title = "Теги",
                options = labels,
                checked = checked,
                inputHint = "Новый тег (например: работа)"
            ) { typedText ->
                val nextTags = linkedSetOf<String>()
                for (i in allOptions.indices) {
                    if (checked[i]) nextTags.add(allOptions[i])
                }
                val typed = typedText
                    .split(',', ' ')
                    .map { it.trim().removePrefix("#").lowercase() }
                    .filter { it.isNotEmpty() && it[0].isLetter() }
                nextTags.addAll(typed)

                for (old in currentTags) {
                    if (old !in nextTags) removeTagFromEditors(old)
                }
                for (added in nextTags) {
                    if (added !in currentTags) addTagToNote(added)
                }
                refreshAll()
            }
        }
    }

    private fun addTagToNote(tag: String) {
        noteExpanded = true
        val current = noteEdit.text.toString().trimEnd()
        val updated = if (current.isEmpty()) "#$tag" else "$current #$tag"
        noteEdit.setText(updated)
        noteEdit.setSelection(updated.length)
    }

    private fun removeTagFromEditors(tag: String) {
        val regex = Regex("""(^|\s)#${Regex.escape(tag)}(?=\s|$)""", RegexOption.IGNORE_CASE)
        titleEdit.setText(titleEdit.text.toString().replace(regex, " ").trim().replace(WHITESPACE_REGEX, " "))
        noteEdit.setText(noteEdit.text.toString().replace(regex, " ").trim().replace(WHITESPACE_REGEX, " "))
    }

    // ---------- Подзадачи ----------

    private fun addNewStep() {
        addStepRow(Step(""), true)
        updateSubtaskProgress()
    }

    private fun addStepRow(step: Step, focus: Boolean) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(3))
        }

        val checkHit = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
        }
        val checkCircle = FrameLayout(this)
        val checkGlyph = ImageView(this).apply {
            setImageResource(R.drawable.ic_check)
            setColorFilter(Pal.TEXT)
        }
        checkCircle.addView(checkGlyph, FrameLayout.LayoutParams(dp(13), dp(13), Gravity.CENTER))
        checkHit.addView(checkCircle, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))

        fun paintStepCheck(done: Boolean) {
            if (done) {
                checkCircle.background = circleBg(Pal.DETAIL_CHECK_FILL)
                checkGlyph.visibility = View.VISIBLE
            } else {
                checkCircle.background = ringCircleBg(Pal.DETAIL_RING, 1.8f)
                checkGlyph.visibility = View.GONE
            }
        }

        val edit = EditText(this).apply {
            setText(step.text)
            hint = "Подзадача"
            setTextColor(if (step.done) Color.parseColor("#7A8096") else Pal.TEXT)
            setHintTextColor(Color.parseColor("#5C6278"))
            textSize = 16f
            background = null
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_NEXT
            strike(step.done)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnEditorActionListener { v, action, _ ->
                if (action == EditorInfo.IME_ACTION_NEXT) {
                    if (v.text.isNotBlank()) addNewStep()
                    true
                } else false
            }
        }

        paintStepCheck(step.done)
        checkHit.setOnClickListener {
            step.done = !step.done
            paintStepCheck(step.done)
            edit.setTextColor(if (step.done) Color.parseColor("#7A8096") else Pal.TEXT)
            edit.strike(step.done)
            updateSubtaskProgress()
        }

        val del = icon(R.drawable.ic_close, Color.parseColor("#626880"), 36, 9) {
            stepsBox.removeView(row)
            stepViews.removeAll { it.second === edit }
            updateSubtaskProgress()
        }

        row.addView(checkHit, LinearLayout.LayoutParams(dp(40), dp(40)))
        row.addView(edit, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.addView(del)
        stepsBox.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        stepViews.add(step to edit)

        if (focus) {
            edit.requestFocus()
            edit.post {
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(edit, 0)
            }
        }
    }

    // ---------- Сохранение ----------

    private fun collect() {
        val t = titleEdit.text.toString().replace('\n', ' ').trim()
        task.title = if (t.isEmpty() && saved) "Без названия" else t
        task.note = noteEdit.text.toString().trim()
        task.steps.clear()
        for ((s, e) in stepViews) {
            val txt = e.text.toString().trim()
            if (txt.isNotEmpty()) {
                s.text = txt
                task.steps.add(s)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        collect()
        outState.putString("task_id", task.id)
        outState.putString("draft_title", titleEdit.text.toString())
        outState.putString("draft_note", noteEdit.text.toString())
        outState.putBoolean("note_expanded", noteExpanded)
        task.due?.let { outState.putString("draft_due", it.toString()) }
        task.remindAt?.let { outState.putString("draft_remind", it.toString()) }
        outState.putBoolean("saved", saved)
        outState.putStringArrayList("steps_text", ArrayList(task.steps.map { it.text }))
        outState.putBooleanArray("steps_done", task.steps.map { it.done }.toBooleanArray())
        outState.putString("draft_attachments", TaskEntity.formatAttachments(task.attachments))
    }

    private fun persist() {
        if (skipSave) return
        collect()
        if (task.title.isBlank()) return
        store.saveAsync(task, folder, requireExisting = saved)
        saved = true
    }

    override fun onPause() {
        super.onPause()
        persist()
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    private fun onTitleCheck() {
        persist()
        if (!saved) return
        when (folder) {
            Folder.PLANNED -> store.completeAsync(task.id)
            Folder.DONE -> store.restoreAsync(task.id)
            else -> {}
        }
        skipSave = true
        finish()
    }

    private fun deleteTask() {
        skipSave = true
        if (saved) store.trashAsync(task.id)
        finish()
    }
}

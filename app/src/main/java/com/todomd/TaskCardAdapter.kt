package com.todomd

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import java.time.LocalDate

/**
 * Карточный адаптер списка задач с разделителями по датам, прогресс-баром подзадач,
 * бейджами метаданных и сворачиваемым блоком «Выполнено сегодня».
 */
class TaskCardAdapter(
    private val ctx: Context,
    private val onCheck: (TaskListItem, Boolean) -> Unit,
    private val onOpen: (TaskListItem) -> Unit,
    private val onToggleCompleted: () -> Unit,
    private val onEmptyChanged: (Boolean) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    sealed class Row {
        data class DateHeader(val label: String) : Row()
        data class TaskCard(
            val item: TaskListItem,
            val listMeta: CustomList?,
            val isCompletedRow: Boolean = false,
            val showDueChip: Boolean = false
        ) : Row()
        data class CompletedHeader(val count: Int, val expanded: Boolean) : Row()
    }

    companion object {
        private const val TYPE_DATE = 0
        private const val TYPE_TASK = 1
        private const val TYPE_COMPLETED_HEADER = 2

        private val COL_DATE_TEXT = Color.parseColor("#C6CAD8")
        private val COL_COMPLETED_TITLE = Color.parseColor("#9BA0B4")
        private val COL_CHEVRON = Color.parseColor("#7D8296")
        private val COL_RING_DEFAULT = Color.parseColor("#6B7082")
        private val COL_NOTE = Color.parseColor("#8D92A4")
        private val COL_CHIP_MUTED = Color.parseColor("#B8BDD0")
        private val COL_INBOX_ICON = Color.parseColor("#E8ECF5")
        private val COL_CHIP_ICON = Color.parseColor("#9DA3B8")
    }

    private val rows = mutableListOf<Row>()
    private var highlightQuery: String = ""
    private var today: LocalDate = LocalDate.now()

    fun submit(newRows: List<Row>, query: String = "") {
        val cleanQuery = query.trim()
        val queryChanged = cleanQuery != highlightQuery
        val newToday = LocalDate.now()
        val dateChanged = newToday != today
        highlightQuery = cleanQuery
        today = newToday

        if (rows.isEmpty() || queryChanged || dateChanged) {
            rows.clear()
            rows.addAll(newRows)
            notifyDataSetChanged()
        } else {
            val oldRows = ArrayList(rows)
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = oldRows.size
                override fun getNewListSize(): Int = newRows.size

                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                    val o = oldRows[oldItemPosition]
                    val n = newRows[newItemPosition]
                    return when {
                        o is Row.DateHeader && n is Row.DateHeader -> o.label == n.label
                        o is Row.CompletedHeader && n is Row.CompletedHeader -> true
                        o is Row.TaskCard && n is Row.TaskCard -> o.item.id == n.item.id
                        else -> false
                    }
                }

                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                    return oldRows[oldItemPosition] == newRows[newItemPosition]
                }
            })
            rows.clear()
            rows.addAll(newRows)
            diff.dispatchUpdatesTo(this)
        }
        val hasAny = rows.any { it is Row.TaskCard || it is Row.CompletedHeader }
        onEmptyChanged(!hasAny)
    }

    fun appendTaskCards(extra: List<Row.TaskCard>) {
        if (extra.isEmpty()) return
        val start = rows.size
        rows.addAll(extra)
        notifyItemRangeInserted(start, extra.size)
        onEmptyChanged(false)
    }

    fun rowAt(position: Int): Row? = rows.getOrNull(position)

    fun activeTaskAt(position: Int): TaskListItem? {
        val r = rows.getOrNull(position) as? Row.TaskCard ?: return null
        return if (r.isCompletedRow) null else r.item
    }

    fun canDrag(fromPos: Int, toPos: Int): Boolean {
        val a = rows.getOrNull(fromPos) as? Row.TaskCard ?: return false
        val b = rows.getOrNull(toPos) as? Row.TaskCard ?: return false
        return !a.isCompletedRow && !b.isCompletedRow
    }

    fun moveItem(fromPos: Int, toPos: Int) {
        if (!canDrag(fromPos, toPos)) return
        val moved = rows.removeAt(fromPos)
        rows.add(toPos, moved)
        notifyItemMoved(fromPos, toPos)
    }

    fun removeAt(position: Int) {
        if (position !in rows.indices) return
        rows.removeAt(position)
        notifyItemRemoved(position)
        val hasAny = rows.any { it is Row.TaskCard || it is Row.CompletedHeader }
        onEmptyChanged(!hasAny)
    }

    fun activeTaskIds(): List<String> =
        rows.mapNotNull { (it as? Row.TaskCard)?.takeIf { c -> !c.isCompletedRow }?.item?.id }

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is Row.DateHeader -> TYPE_DATE
        is Row.TaskCard -> TYPE_TASK
        is Row.CompletedHeader -> TYPE_COMPLETED_HEADER
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder = when (viewType) {
        TYPE_DATE -> DateVH.create(ctx)
        TYPE_COMPLETED_HEADER -> CompletedHeaderVH.create(ctx, onToggleCompleted)
        else -> TaskVH.create(ctx, onCheck, onOpen)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.DateHeader -> (holder as DateVH).bind(row.label)
            is Row.CompletedHeader -> (holder as CompletedHeaderVH).bind(row.count, row.expanded)
            is Row.TaskCard -> (holder as TaskVH).bind(row, highlightQuery, today)
        }
    }

    // --- Date divider pill ---

    private class DateVH(itemView: View, val pill: TextView) : RecyclerView.ViewHolder(itemView) {
        fun bind(label: String) {
            pill.text = label
        }

        companion object {
            fun create(ctx: Context): DateVH {
                val wrap = FrameLayout(ctx).apply {
                    layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
                    setPadding(ctx.dp(16), ctx.dp(6), ctx.dp(16), ctx.dp(10))
                }
                val pill = TextView(ctx).apply {
                    textSize = 13f
                    setTextColor(COL_DATE_TEXT)
                    typeface = Pal.FONT_MEDIUM
                    background = ctx.roundStrokeBg(Pal.DATE_PILL_BG, Pal.DATE_PILL_STROKE, 1f, 16)
                    setPadding(ctx.dp(16), ctx.dp(6), ctx.dp(16), ctx.dp(6))
                }
                wrap.addView(
                    pill,
                    FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER_HORIZONTAL)
                )
                return DateVH(wrap, pill)
            }
        }
    }

    // --- Collapsible "Выполнено сегодня (N)" card ---

    private class CompletedHeaderVH(
        itemView: View,
        val title: TextView,
        val chevron: ImageView
    ) : RecyclerView.ViewHolder(itemView) {
        fun bind(count: Int, expanded: Boolean) {
            title.text = "Выполнено сегодня ($count)"
            chevron.rotation = if (expanded) 180f else 0f
        }

        companion object {
            fun create(ctx: Context, onToggle: () -> Unit): CompletedHeaderVH {
                val outer = FrameLayout(ctx).apply {
                    layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
                    setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(10))
                }
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = ctx.roundStrokeBg(Pal.DATE_PILL_BG, Pal.LIST_CARD_STROKE, 1f, 18)
                    setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onToggle() }
                }

                val badge = FrameLayout(ctx).apply {
                    background = ctx.circleBg(Pal.GREEN_TINT_BG)
                }
                val checkIcon = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check)
                    setColorFilter(Pal.GREEN_FILL)
                }
                badge.addView(checkIcon, FrameLayout.LayoutParams(ctx.dp(14), ctx.dp(14), Gravity.CENTER))

                val title = TextView(ctx).apply {
                    textSize = 14.5f
                    setTextColor(COL_COMPLETED_TITLE)
                    typeface = Pal.FONT_MEDIUM
                }

                val chevron = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_chevron_down)
                    setColorFilter(COL_CHEVRON)
                }

                card.addView(badge, LinearLayout.LayoutParams(ctx.dp(26), ctx.dp(26)))
                card.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = ctx.dp(12) })
                card.addView(chevron, LinearLayout.LayoutParams(ctx.dp(20), ctx.dp(20)))

                outer.addView(card, FrameLayout.LayoutParams(MATCH, WRAP))
                return CompletedHeaderVH(outer, title, chevron)
            }
        }
    }

    // --- Task Card with pooled chip views and reusable drawables ---

    private class TaskVH(
        val outer: FrameLayout,
        val card: LinearLayout,
        val checkHit: FrameLayout,
        val checkCircle: FrameLayout,
        val checkGlyph: ImageView,
        val title: TextView,
        val noteView: TextView,
        val progressRow: LinearLayout,
        val progressFill: View,
        val progressText: TextView,
        val chipsRow: FlowRow,
        val timeChip: TextView,
        val listChip: TextView,
        val inboxChip: LinearLayout,
        val importantChip: TextView,
        val repeatChip: LinearLayout,
        val attachChip: LinearLayout,
        val attachLabel: TextView,
        val tagChip1: TextView,
        val tagChip2: TextView,
        val completedCircleDrawable: GradientDrawable,
        val ringDrawable: GradientDrawable,
        val ringStrokePx: Int,
        val trackPx: Int,
        val minFillPx: Int
    ) : RecyclerView.ViewHolder(outer) {

        var boundItem: TaskListItem? = null
        var boundCompleted: Boolean = false

        fun bind(row: Row.TaskCard, query: String, today: LocalDate) {
            val item = row.item
            val completed = row.isCompletedRow || item.completed != null
            boundItem = item
            boundCompleted = completed

            card.alpha = if (completed) 0.78f else 1f

            // Checkbox ring / completed green check (zero allocations)
            if (completed) {
                if (checkCircle.background !== completedCircleDrawable) {
                    checkCircle.background = completedCircleDrawable
                }
                checkGlyph.visibility = View.VISIBLE
            } else {
                val ringColor = when {
                    item.starred -> Pal.PINK
                    item.stepsTotal > 0 -> Pal.BLUE
                    else -> COL_RING_DEFAULT
                }
                ringDrawable.setStroke(ringStrokePx, ringColor)
                if (checkCircle.background !== ringDrawable) {
                    checkCircle.background = ringDrawable
                }
                checkGlyph.visibility = View.GONE
            }

            // Title
            title.text = highlightText(item.title, query)
            title.setTextColor(if (completed) Pal.DONE else Pal.TEXT)
            title.strike(completed)

            // Note preview or search match snippet
            val secondaryText = when {
                !item.matchSnippet.isNullOrBlank() -> item.matchSnippet
                !completed && item.notePreview.isNotBlank() -> item.notePreview
                else -> ""
            }
            if (secondaryText.isNotEmpty()) {
                noteView.visibility = View.VISIBLE
                noteView.text = if (!item.matchSnippet.isNullOrBlank()) {
                    highlightText(secondaryText, query)
                } else {
                    secondaryText
                }
            } else {
                noteView.visibility = View.GONE
            }

            // Subtask green progress bar
            if (!completed && item.stepsTotal > 0) {
                progressRow.visibility = View.VISIBLE
                val ratio = (item.stepsDone.toFloat() / item.stepsTotal.toFloat()).coerceIn(0f, 1f)
                val fillPx = if (item.stepsDone == 0) 0 else (trackPx * ratio).toInt().coerceAtLeast(minFillPx)
                val lp = progressFill.layoutParams
                if (lp.width != fillPx) {
                    lp.width = fillPx
                    progressFill.layoutParams = lp
                }
                progressFill.visibility = if (fillPx > 0) View.VISIBLE else View.GONE
                progressText.text = Fmt.pluralSubtasks(item.stepsDone, item.stepsTotal)
            } else {
                progressRow.visibility = View.GONE
            }

            // Bottom metadata chips (all pre-created and toggled via visibility — zero View/Drawable allocations!)
            var visibleChips = 0

            // 1. Time / Reminder chip
            val rem = item.remindAt
            if (rem != null && !completed) {
                val timeLabel = if (row.showDueChip) Fmt.reminderShort(rem, today) else Fmt.timeOnly(rem)
                val isPrimaryTime = item.starred
                bindStyledChip(
                    chip = timeChip,
                    text = timeLabel,
                    bgColor = if (isPrimaryTime) Pal.TIME_CHIP_BG else Pal.LIST_CHIP_BG,
                    textColor = if (isPrimaryTime) Pal.TIME_CHIP_TEXT else COL_CHIP_MUTED,
                    bold = true
                )
                timeChip.visibility = View.VISIBLE
                visibleChips++
            } else if (row.showDueChip && item.due != null) {
                val overdue = !completed && item.due.isBefore(today)
                bindStyledChip(
                    chip = timeChip,
                    text = Fmt.dueWord(item.due, today).replaceFirstChar { it.uppercaseChar() },
                    bgColor = if (overdue) Pal.IMPORTANT_BG else Pal.LIST_CHIP_BG,
                    textColor = if (overdue) Pal.IMPORTANT_TEXT else COL_CHIP_MUTED,
                    bold = overdue
                )
                timeChip.visibility = View.VISIBLE
                visibleChips++
            } else {
                timeChip.visibility = View.GONE
            }

            // 2. Folder / List chip
            val meta = row.listMeta
            if (meta != null) {
                listChip.text = "${meta.icon} ${meta.name}"
                listChip.visibility = View.VISIBLE
                inboxChip.visibility = View.GONE
                visibleChips++
            } else {
                listChip.visibility = View.GONE
                inboxChip.visibility = View.VISIBLE
                visibleChips++
            }

            // 3. Important badge
            if (item.starred) {
                importantChip.visibility = View.VISIBLE
                visibleChips++
            } else {
                importantChip.visibility = View.GONE
            }

            // 4. Repeat icon badge
            if (item.hasRepeat) {
                repeatChip.visibility = View.VISIBLE
                visibleChips++
            } else {
                repeatChip.visibility = View.GONE
            }

            // 5. Attachments count badge
            if (item.attachmentsCount > 0) {
                attachLabel.text = item.attachmentsCount.toString()
                attachChip.visibility = View.VISIBLE
                visibleChips++
            } else {
                attachChip.visibility = View.GONE
            }

            // 6. Tags (max 2)
            val tags = item.tags
            if (tags.isNotEmpty()) {
                tagChip1.text = "#${tags[0]}"
                tagChip1.visibility = View.VISIBLE
                visibleChips++
            } else {
                tagChip1.visibility = View.GONE
            }
            if (tags.size >= 2) {
                tagChip2.text = "#${tags[1]}"
                tagChip2.visibility = View.VISIBLE
                visibleChips++
            } else {
                tagChip2.visibility = View.GONE
            }

            chipsRow.visibility = if (visibleChips > 0) View.VISIBLE else View.GONE
        }

        private fun bindStyledChip(chip: TextView, text: String, bgColor: Int, textColor: Int, bold: Boolean) {
            chip.text = text
            chip.setTextColor(textColor)
            chip.typeface = if (bold) Typeface.DEFAULT_BOLD else Pal.FONT_MEDIUM
            (chip.background as? GradientDrawable)?.setColor(bgColor)
        }

        private fun highlightText(text: String, query: String): CharSequence {
            if (query.isEmpty()) return text
            val idx = text.indexOf(query, ignoreCase = true)
            if (idx < 0) return text
            return SpannableString(text).apply {
                setSpan(
                    BackgroundColorSpan(Pal.BLUE_BTN),
                    idx,
                    (idx + query.length).coerceAtMost(text.length),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                setSpan(
                    ForegroundColorSpan(Pal.TEXT),
                    idx,
                    (idx + query.length).coerceAtMost(text.length),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }

        companion object {
            private fun createTextChip(
                ctx: Context,
                bgColor: Int,
                textColor: Int,
                bold: Boolean,
                initialText: String = ""
            ): TextView = TextView(ctx).apply {
                text = initialText
                textSize = 12.5f
                setTextColor(textColor)
                typeface = if (bold) Typeface.DEFAULT_BOLD else Pal.FONT_MEDIUM
                background = ctx.roundBg(bgColor, 8)
                setPadding(ctx.dp(9), ctx.dp(4), ctx.dp(9), ctx.dp(4))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                visibility = View.GONE
            }

            private fun createInboxChip(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ctx.roundBg(Pal.LIST_CHIP_BG, 8)
                setPadding(ctx.dp(8), ctx.dp(4), ctx.dp(9), ctx.dp(4))
                val iv = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_inbox)
                    setColorFilter(COL_INBOX_ICON)
                }
                addView(iv, LinearLayout.LayoutParams(ctx.dp(13), ctx.dp(13)).apply { marginEnd = ctx.dp(5) })
                addView(
                    TextView(ctx).apply {
                        text = "Входящие"
                        textSize = 12.5f
                        setTextColor(COL_DATE_TEXT)
                        typeface = Pal.FONT_MEDIUM
                        maxLines = 1
                    }
                )
                visibility = View.GONE
            }

            private fun createIconChip(ctx: Context, iconRes: Int, withLabel: Boolean): Pair<LinearLayout, TextView?> {
                var labelTv: TextView? = null
                val box = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = ctx.roundBg(Pal.LIST_CHIP_BG, 8)
                    setPadding(ctx.dp(8), ctx.dp(4), ctx.dp(8), ctx.dp(4))
                    val iv = ImageView(ctx).apply {
                        setImageResource(iconRes)
                        setColorFilter(COL_CHIP_ICON)
                    }
                    addView(iv, LinearLayout.LayoutParams(ctx.dp(13), ctx.dp(13)))
                    if (withLabel) {
                        labelTv = TextView(ctx).apply {
                            textSize = 12.5f
                            setTextColor(COL_CHIP_MUTED)
                            typeface = Pal.FONT_MEDIUM
                        }
                        addView(labelTv, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = ctx.dp(4) })
                    }
                    visibility = View.GONE
                }
                return box to labelTv
            }

            fun create(
                ctx: Context,
                onCheck: (TaskListItem, Boolean) -> Unit,
                onOpen: (TaskListItem) -> Unit
            ): TaskVH {
                val outer = FrameLayout(ctx).apply {
                    layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
                    setPadding(ctx.dp(16), 0, ctx.dp(16), ctx.dp(12))
                }

                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                    background = ctx.roundStrokeBg(Pal.LIST_CARD, Pal.LIST_CARD_STROKE, 1f, 20)
                    setPadding(ctx.dp(8), ctx.dp(14), ctx.dp(16), ctx.dp(14))
                    isClickable = true
                    isFocusable = true
                }

                val checkHit = FrameLayout(ctx).apply {
                    isClickable = true
                    isFocusable = true
                }
                val checkCircle = FrameLayout(ctx)
                val checkGlyph = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check)
                    setColorFilter(Pal.TEXT)
                    visibility = View.GONE
                }
                checkCircle.addView(checkGlyph, FrameLayout.LayoutParams(ctx.dp(13), ctx.dp(13), Gravity.CENTER))
                checkHit.addView(checkCircle, FrameLayout.LayoutParams(ctx.dp(24), ctx.dp(24), Gravity.CENTER))

                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                }

                val title = TextView(ctx).apply {
                    textSize = 16.5f
                    setTextColor(Pal.TEXT)
                    typeface = Typeface.DEFAULT_BOLD
                    setLineSpacing(0f, 1.15f)
                }

                val noteView = TextView(ctx).apply {
                    textSize = 13.5f
                    setTextColor(COL_NOTE)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setLineSpacing(0f, 1.15f)
                    visibility = View.GONE
                }

                val progressRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    visibility = View.GONE
                }
                val progressTrack = FrameLayout(ctx).apply {
                    background = ctx.roundBg(Pal.GREEN_TRACK, 3)
                }
                val progressFill = View(ctx).apply {
                    background = ctx.roundBg(Pal.GREEN_FILL, 3)
                }
                progressTrack.addView(progressFill, FrameLayout.LayoutParams(0, MATCH))
                val progressText = TextView(ctx).apply {
                    textSize = 12.5f
                    setTextColor(COL_NOTE)
                }
                progressRow.addView(progressTrack, LinearLayout.LayoutParams(ctx.dp(116), ctx.dp(6)))
                progressRow.addView(progressText, LinearLayout.LayoutParams(WRAP, WRAP).apply {
                    marginStart = ctx.dp(10)
                })

                val chipsRow = FlowRow(ctx, hGapDp = 6, vGapDp = 6)

                val timeChip = createTextChip(ctx, Pal.LIST_CHIP_BG, COL_CHIP_MUTED, bold = true)
                val listChip = createTextChip(ctx, Pal.LIST_CHIP_BG, COL_DATE_TEXT, bold = false)
                val inboxChip = createInboxChip(ctx)
                val importantChip = createTextChip(ctx, Pal.IMPORTANT_BG, Pal.IMPORTANT_TEXT, bold = true, initialText = "Важно")
                val (repeatChip, _) = createIconChip(ctx, R.drawable.ic_repeat, withLabel = false)
                val (attachChip, attachLabel) = createIconChip(ctx, R.drawable.ic_attach, withLabel = true)
                val tagChip1 = createTextChip(ctx, Pal.TAG_BG, Pal.TAG_TEXT, bold = false)
                val tagChip2 = createTextChip(ctx, Pal.TAG_BG, Pal.TAG_TEXT, bold = false)

                chipsRow.addView(timeChip)
                chipsRow.addView(listChip)
                chipsRow.addView(inboxChip)
                chipsRow.addView(importantChip)
                chipsRow.addView(repeatChip)
                chipsRow.addView(attachChip)
                chipsRow.addView(tagChip1)
                chipsRow.addView(tagChip2)

                col.addView(title, LinearLayout.LayoutParams(MATCH, WRAP))
                col.addView(noteView, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(4) })
                col.addView(progressRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(9) })
                col.addView(chipsRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(10) })

                card.addView(checkHit, LinearLayout.LayoutParams(ctx.dp(42), ctx.dp(42)).apply {
                    topMargin = -ctx.dp(6)
                })
                card.addView(col, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                    marginStart = ctx.dp(4)
                })

                outer.addView(card, FrameLayout.LayoutParams(MATCH, WRAP))

                val strokePx = (2f * ctx.resources.displayMetrics.density + 0.5f).toInt().coerceAtLeast(2)
                val vh = TaskVH(
                    outer = outer,
                    card = card,
                    checkHit = checkHit,
                    checkCircle = checkCircle,
                    checkGlyph = checkGlyph,
                    title = title,
                    noteView = noteView,
                    progressRow = progressRow,
                    progressFill = progressFill,
                    progressText = progressText,
                    chipsRow = chipsRow,
                    timeChip = timeChip,
                    listChip = listChip,
                    inboxChip = inboxChip,
                    importantChip = importantChip,
                    repeatChip = repeatChip,
                    attachChip = attachChip,
                    attachLabel = attachLabel!!,
                    tagChip1 = tagChip1,
                    tagChip2 = tagChip2,
                    completedCircleDrawable = ctx.circleBg(Pal.GREEN_FILL),
                    ringDrawable = ctx.ringCircleBg(COL_RING_DEFAULT, 2f),
                    ringStrokePx = strokePx,
                    trackPx = ctx.dp(116),
                    minFillPx = ctx.dp(8)
                )
                card.setOnClickListener { vh.boundItem?.let(onOpen) }
                checkHit.setOnClickListener { vh.boundItem?.let { onCheck(it, vh.boundCompleted) } }
                return vh
            }
        }
    }
}

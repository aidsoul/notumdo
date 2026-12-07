package com.todomd

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** «Корзина»: файлы из КорзинаTodo. Нажатие — восстановить или удалить навсегда. */
class TrashActivity : Activity() {
    private lateinit var store: Store
    private lateinit var adapter: TaskAdapter
    private lateinit var emptyView: TextView
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var loadJob: Job? = null
    private var loadedCount = 0
    private var hasMore = true
    private var isLoading = false

    companion object {
        private const val PAGE_SIZE = 50
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store.get(this)

        adapter = TaskAdapter(
            this, Mode.TRASH,
            onCheck = { item ->
                uiScope.launch {
                    withContext(Dispatchers.IO) { store.untrash(item.id) }
                    reload()
                }
            },
            onStar = {},
            onOpen = { t -> askAction(t) },
            onEmptyChanged = { isEmpty ->
                emptyView.visibility = if (isEmpty) View.VISIBLE else View.GONE
            }
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Pal.BG)
            fitsSystemWindows = true
        }
        root.addView(header("Корзина", Pal.TEXT, true) { v ->
            showPaperMenu(
                v,
                listOf(
                    PaperMenuItem("Очистить корзину", R.drawable.ic_delete) {
                        confirmEmpty()
                    }
                )
            )
        })

        emptyView = label("Корзина пуста", 15f, Pal.SYNTAX).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val lm = LinearLayoutManager(this)
        val list = RecyclerView(this).apply {
            layoutManager = lm
            adapter = this@TrashActivity.adapter
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    val totalItemCount = lm.itemCount
                    val lastVisible = lm.findLastVisibleItemPosition()
                    if (!isLoading && hasMore && totalItemCount > 0 &&
                        lastVisible >= totalItemCount - 5
                    ) {
                        loadNextPage()
                    }
                }
            })
        }
        val frame = FrameLayout(this)
        frame.addView(list, FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(emptyView, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(frame, LinearLayout.LayoutParams(MATCH, 0, 1f))

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    private fun reload() {
        loadJob?.cancel()
        loadedCount = 0
        hasMore = true
        isLoading = true
        loadJob = uiScope.launch {
            try {
                val items = store.trashListItems(PAGE_SIZE, 0)
                adapter.set(items)
                loadedCount = items.size
                hasMore = items.size == PAGE_SIZE
            } finally {
                if (loadJob === coroutineContext[Job]) {
                    isLoading = false
                }
            }
        }
    }

    private fun loadNextPage() {
        if (isLoading || !hasMore) return
        isLoading = true
        loadJob = uiScope.launch {
            try {
                val more = store.trashListItems(PAGE_SIZE, loadedCount)
                adapter.append(more)
                loadedCount += more.size
                hasMore = more.size == PAGE_SIZE
            } finally {
                if (loadJob === coroutineContext[Job]) {
                    isLoading = false
                }
            }
        }
    }

    private fun askAction(t: TaskListItem) {
        PaperModal.actions(
            ctx = this,
            title = t.title,
            items = listOf("Восстановить", "Удалить навсегда")
        ) { which ->
            uiScope.launch {
                withContext(Dispatchers.IO) {
                    if (which == 0) store.untrash(t.id) else store.deleteForever(t.id)
                }
                reload()
            }
        }
    }

    private fun confirmEmpty() {
        PaperModal.confirm(
            ctx = this,
            title = "Очистить корзину?",
            message = "Файлы будут удалены без возможности восстановления."
        ) {
            uiScope.launch {
                withContext(Dispatchers.IO) { store.emptyTrash() }
                reload()
            }
        }
    }
}

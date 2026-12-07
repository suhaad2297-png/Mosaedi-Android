package com.mosaedi.assistant

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class HistoryActivity : AppCompatActivity() {
    private lateinit var db: ChatDb
    private lateinit var prefs: Prefs
    private lateinit var adapter: ConversationAdapter
    private lateinit var emptyView: TextView
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        db = ChatDb(this)
        prefs = Prefs(this)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.inflateMenu(R.menu.history_menu)
        toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_delete_all) { confirmDeleteAll(); true } else false
        }

        emptyView = findViewById(R.id.emptyView)
        adapter = ConversationAdapter(
            onOpen = { c ->
                prefs.currentConversationId = c.id
                finish()
            },
            onDelete = { c -> confirmDelete(c) }
        )
        val list = findViewById<RecyclerView>(R.id.list)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun load() {
        executor.execute {
            val items = db.conversations()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                adapter.submit(items)
                emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun confirmDelete(c: Conversation) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_conversation)
            .setMessage(R.string.delete_conversation_confirm)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                executor.execute {
                    db.deleteConversation(c.id)
                    if (prefs.currentConversationId == c.id) prefs.currentConversationId = -1L
                    load()
                }
            }
            .show()
    }

    private fun confirmDeleteAll() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.menu_delete_all)
            .setMessage(R.string.delete_all_confirm)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                executor.execute {
                    db.deleteAll()
                    prefs.currentConversationId = -1L
                    load()
                }
            }
            .show()
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }
}

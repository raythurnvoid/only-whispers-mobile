package com.raythurnvoid.onlywhispers

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.textclassifier.TextClassifier
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Let Android handle word selection and the handles. Keep Copy on the same safe path as the button. */
class TranscriptText(context: Context, attrs: AttributeSet) : TextView(context, attrs) {
    internal var reads = TranscriptReads(context::writeClip)
    internal lateinit var result: (CopyResult) -> Unit

    init {
        privateSelection(false)
    }

    override fun onTextContextMenuItem(id: Int): Boolean {
        if (id != android.R.id.copy) return super.onTextContextMenuItem(id)
        result(reads.copy(text, selectionStart, selectionEnd))
        return true
    }
}

class PrivateInput(context: Context, attrs: AttributeSet) : EditText(context, attrs) {
    init {
        privateSelection(true)
    }

    override fun onTextContextMenuItem(id: Int): Boolean {
        if (id != android.R.id.copy && id != android.R.id.cut) return super.onTextContextMenuItem(id)
        val start = minOf(selectionStart, selectionEnd)
        val end = maxOf(selectionStart, selectionEnd)
        when (copyText(text, start, end, context::writeClip)) {
            CopyResult.Copied -> {
                if (id == android.R.id.cut) text.delete(start, end)
                if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
            }
            CopyResult.TooLong -> Toast.makeText(context, R.string.copy_shorter, Toast.LENGTH_LONG).show()
            CopyResult.Failed -> Toast.makeText(context, R.string.copy_failed, Toast.LENGTH_LONG).show()
        }
        return true
    }
}

private fun TextView.privateSelection(editable: Boolean) {
    setTextClassifier(TextClassifier.NO_OP)
    customSelectionActionModeCallback = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu) = true
        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            // Other apps can add actions that send them the selected text.
            var changed = false
            for (i in menu.size() - 1 downTo 0) {
                val item = menu.getItem(i)
                if (editable && item.itemId in listOf(android.R.id.cut, android.R.id.paste, android.R.id.pasteAsPlainText)) continue
                if (item.itemId != android.R.id.copy && item.itemId != android.R.id.selectAll && item.isVisible) {
                    item.isVisible = false
                    changed = true
                }
            }
            return changed
        }
        override fun onActionItemClicked(mode: ActionMode, item: MenuItem) = false
        override fun onDestroyActionMode(mode: ActionMode) {}
    }
}

/** A read-only transcript. A refresh of the same text must leave selection and scroll alone. */
class TranscriptView(context: Context, attrs: AttributeSet) : ScrollView(context, attrs) {
    private val passage get() = findViewById<TranscriptText>(R.id.passage)
    internal var copyWhole: (() -> Unit)? = null

    override fun onFinishInflate() {
        super.onFinishInflate()
        passage.result = ::showResult
        findViewById<View>(R.id.copy_text).setOnClickListener {
            copyWhole?.invoke() ?: showResult(passage.reads.copy(passage.text))
        }
    }

    fun showText(value: String) {
        if (value.contentEquals(passage.text)) return
        passage.text = value
        scrollTo(0, 0)
        findViewById<View>(R.id.reading).scrollTo(0, 0)
        findViewById<View>(R.id.copy_result).visibility = GONE
    }

    internal fun showResult(result: CopyResult) {
        findViewById<TextView>(R.id.copy_result).run {
            visibility = if (result == CopyResult.Copied && Build.VERSION.SDK_INT >= 33) GONE else VISIBLE
            setText(when (result) {
                CopyResult.Copied -> R.string.copied
                CopyResult.TooLong -> R.string.copy_shorter
                CopyResult.Failed -> R.string.copy_failed
            })
        }
    }
}

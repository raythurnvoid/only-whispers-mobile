package com.raythurnvoid.onlywhispers

import android.content.Context
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.widget.TextView
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date

internal fun View.show(visible: Boolean) {
    visibility = if (visible) View.VISIBLE else View.GONE
}

internal fun JSONObject.handle() = stringOrNull("row") ?: getString("wordHandle")

internal class LibraryRows(
    private val context: Context,
    private val action: (JSONObject, View) -> Unit,
) : BaseAdapter() {
    val pages = ArrayDeque<JSONObject>()
    private var items = emptyList<JSONObject>()
    var words = false

    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()

    fun clear() {
        pages.clear()
        items = emptyList()
        notifyDataSetChanged()
    }

    fun display(page: JSONObject, direction: Int, anchor: String?): Int {
        if (direction == 0) pages.clear()
        if (direction < 0) pages.addFirst(page) else pages.addLast(page)
        if (pages.size > 3) {
            if (direction < 0) pages.removeLast() else pages.removeFirst()
        }
        items = pages.flatMap { data ->
            val list = data.getJSONArray("items")
            List(list.length()) { list.getJSONObject(it) }
        }
        notifyDataSetChanged()
        return items.indexOfFirst { it.handle() == anchor }.coerceAtLeast(0)
    }

    fun day(index: Int): String {
        val at = items.getOrNull(index)?.stringOrNull("at") ?: return context.getString(R.string.no_date)
        val date = Instant.parse(at).atZone(ZoneId.systemDefault()).toLocalDate()
        val today = LocalDate.now()
        return when (date) {
            today -> context.getString(R.string.today)
            today.minusDays(1) -> context.getString(R.string.yesterday)
            else -> date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
        }
    }

    fun time(item: JSONObject): String {
        val at = item.stringOrNull("at") ?: return ""
        return DateFormat.getTimeFormat(context).format(Date.from(Instant.parse(at)))
    }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val row = convertView ?: LayoutInflater.from(context).inflate(R.layout.library_item, parent, false)
        val item = items[position]
        row.findViewById<TextView>(R.id.date_group).run {
            val header = !words && position > 0 && day(position) != day(position - 1)
            show(header)
            text = if (header) day(position) else ""
        }
        row.findViewById<TextView>(R.id.time).run {
            show(!words)
            text = if (words) "" else time(item)
        }
        row.findViewById<TextView>(R.id.preview).run {
            val failed = !words && item.optString("status") == "failed"
            setTextColor(context.getColor(if (failed) R.color.problem else R.color.ink))
            text = when {
                words -> item.getString("spelling")
                item.getString("status") == "discarded" -> {
                    val seconds = item.optLong("durationMs", -1)
                    val duration = if (seconds < 0) "" else " · " +
                        context.getString(R.string.recording_duration, seconds / 60000, seconds / 1000 % 60)
                    context.getString(R.string.discarded) + duration
                }
                else -> {
                    val preview = item.optString("preview") + if (item.optBoolean("more")) "…" else ""
                    if (failed) {
                        context.getString(when (item.optString("reason")) {
                            "no_speech" -> R.string.no_speech
                            "model_setup" -> R.string.model_setup
                            else -> R.string.failed_entry
                        }) +
                            if (preview.isEmpty()) "" else "\n$preview"
                    } else preview
                }
            }
        }
        row.findViewById<ImageButton>(R.id.item_action).run {
            // ImageButton resets XML focusability. A focusable child blocks ListView row taps.
            isFocusable = false
            show(words || item.allowed("text"))
            setImageResource(if (words) R.drawable.menu else R.drawable.copy_mark)
            contentDescription = context.getString(if (words) R.string.more_actions else R.string.copy_text)
            setOnClickListener { action(item, this) }
        }
        return row
    }
}

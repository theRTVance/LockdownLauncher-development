package com.rtvance.lockdownlauncher

import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/**
 * A single app-tray grid entry: real icon + label + the package to launch on tap.
 */
data class AppTrayEntry(
    val label: String,
    val packageName: String,
    val icon: Drawable?
)

/**
 * Stage 23: RecyclerView grid adapter for [AppTrayActivity] — real icon-tile layout (matching a
 * standard Android app drawer) instead of Stage 20's vertical list-of-rows, with live text
 * filtering via [filter].
 */
class AppTrayAdapter(
    private val allEntries: List<AppTrayEntry>,
    private val onEntryClick: (AppTrayEntry) -> Unit
) : RecyclerView.Adapter<AppTrayAdapter.ViewHolder>() {

    private var shownEntries: List<AppTrayEntry> = allEntries

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.image_app_icon)
        val label: TextView = view.findViewById(R.id.text_app_label)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_app_tray_icon, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val entry = shownEntries[position]
        holder.icon.setImageDrawable(entry.icon)
        holder.label.text = entry.label
        holder.itemView.setOnClickListener { onEntryClick(entry) }
    }

    override fun getItemCount(): Int = shownEntries.size

    /** Filters the visible grid to entries whose label contains [query] (case-insensitive);
     *  a blank query shows everything again. */
    fun filter(query: String) {
        shownEntries = if (query.isBlank()) {
            allEntries
        } else {
            allEntries.filter { it.label.contains(query, ignoreCase = true) }
        }
        notifyDataSetChanged()
    }
}

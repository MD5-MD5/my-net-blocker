package com.myapps.netblocker

import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import kotlin.math.ceil

data class AppEntry(
    val packageName: String,
    val label: String,
    val icon: Drawable,
    val isSystem: Boolean,
    var isBlocked: Boolean,
    var tempAllowExpiryMs: Long?
)

class AppAdapter(
    private val onToggleBlock: (AppEntry, Boolean) -> Unit,
    private val onToggleTempPause: (AppEntry) -> Unit
) : RecyclerView.Adapter<AppAdapter.ViewHolder>() {

    private val items = mutableListOf<AppEntry>()

    fun submitList(newItems: List<AppEntry>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_app, parent, false)
        return ViewHolder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        val now = System.currentTimeMillis()
        val expiry = item.tempAllowExpiryMs
        val isPaused = item.isBlocked && expiry != null && expiry > now

        holder.icon.setImageDrawable(item.icon)
        holder.name.text = item.label

        when {
            isPaused -> {
                val minsLeft = ceil((expiry!! - now) / 60000.0).toInt().coerceAtLeast(1)
                holder.status.text = "Paused • ${minsLeft}m left"
                holder.pauseBtn.visibility = View.VISIBLE
                holder.pauseBtn.text = "Resume"
            }
            item.isBlocked -> {
                holder.status.text = "Internet blocked"
                holder.pauseBtn.visibility = View.VISIBLE
                holder.pauseBtn.text = "Pause 10m"
            }
            else -> {
                holder.status.text = if (item.isSystem) "System app • Allowed" else "Allowed"
                holder.pauseBtn.visibility = View.GONE
            }
        }

        holder.blockSwitch.setOnCheckedChangeListener(null)
        holder.blockSwitch.isChecked = item.isBlocked
        holder.blockSwitch.setOnCheckedChangeListener { _, isChecked ->
            onToggleBlock(item, isChecked)
        }

        holder.pauseBtn.setOnClickListener {
            onToggleTempPause(item)
        }
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.appIcon)
        val name: TextView = view.findViewById(R.id.appName)
        val status: TextView = view.findViewById(R.id.appStatus)
        val pauseBtn: MaterialButton = view.findViewById(R.id.btnTempPause)
        val blockSwitch: MaterialSwitch = view.findViewById(R.id.switchBlock)
    }
}

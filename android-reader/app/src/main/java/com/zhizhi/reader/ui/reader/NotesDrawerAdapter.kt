package com.zhizhi.reader.ui.reader

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.zhizhi.reader.databinding.ItemNoteCardBinding
import com.zhizhi.reader.model.TextAnnotation

class NotesDrawerAdapter(
    private val onJumpToNote: (TextAnnotation) -> Unit,
    private val onEditNote: (TextAnnotation) -> Unit,
    private val onDeleteNote: (TextAnnotation) -> Unit
) : ListAdapter<TextAnnotation, NotesDrawerAdapter.VH>(DIFF) {

    private var isDark: Boolean = false

    fun setDarkTheme(dark: Boolean) {
        if (isDark != dark) {
            isDark = dark
            notifyDataSetChanged()
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemNoteCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    inner class VH(private val b: ItemNoteCardBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: TextAnnotation) {
            val density = b.root.resources.displayMetrics.density
            val cardBg = Color.parseColor(if (isDark) "#272420" else "#FFFDF9")
            val cardLine = Color.parseColor(if (isDark) "#3E3830" else "#E4DCCE")
            val noteBg = Color.parseColor(if (isDark) "#1E1C19" else "#F3EEE5")
            val textStrong = Color.parseColor(if (isDark) "#F7F3EC" else "#171310")
            val text = Color.parseColor(if (isDark) "#EAE4DB" else "#27221E")
            val muted = Color.parseColor(if (isDark) "#ADA397" else "#5F564D")
            val accent = Color.parseColor(if (isDark) "#8AB5D9" else "#2C5270")
            val warn = Color.parseColor(if (isDark) "#F09180" else "#A33120")

            b.root.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 9f * density
                setColor(cardBg)
                setStroke((1f * density).toInt().coerceAtLeast(1), cardLine)
            }
            b.tvNoteSection.setTextColor(if (item.unresolved) warn else muted)
            b.tvNoteExcerpt.setTextColor(textStrong)
            b.tvNoteBody.setTextColor(text)
            b.tvNoteBody.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 6f * density
                setColor(noteBg)
            }
            b.btnNoteEdit.setTextColor(accent)
            b.btnNoteDelete.setTextColor(warn)

            val dotColorHex = when (item.color) {
                "green" -> if (isDark) "#52B788" else "#2E9464"
                "blue" -> if (isDark) "#68A8E5" else "#3B82C4"
                "pink" -> if (isDark) "#E67A8E" else "#D1546A"
                else -> if (isDark) "#DFB33A" else "#E5B832"
            }
            b.vNoteColorDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(dotColorHex))
            }

            val baseSection = item.unitTitle.ifBlank { "正文摘录" }
            b.tvNoteSection.text = if (item.unresolved) "[原文变动·未定位] $baseSection" else baseSection
            b.tvNoteExcerpt.text = item.exact.replace("\n", " ").trim()

            if (item.note.isNotBlank()) {
                b.tvNoteBody.visibility = View.VISIBLE
                b.tvNoteBody.text = item.note.trim()
                b.btnNoteEdit.text = "编辑"
            } else {
                b.tvNoteBody.visibility = View.GONE
                b.btnNoteEdit.text = "批注"
            }

            b.root.setOnClickListener { onJumpToNote(item) }
            b.btnNoteEdit.setOnClickListener { onEditNote(item) }
            b.btnNoteDelete.setOnClickListener { onDeleteNote(item) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<TextAnnotation>() {
            override fun areItemsTheSame(oldItem: TextAnnotation, newItem: TextAnnotation): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: TextAnnotation, newItem: TextAnnotation): Boolean =
                oldItem == newItem
        }
    }
}

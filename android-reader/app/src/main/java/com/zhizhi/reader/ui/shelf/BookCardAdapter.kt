package com.zhizhi.reader.ui.shelf

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.zhizhi.reader.databinding.ItemBookCardBinding
import com.zhizhi.reader.model.BookMeta

class BookCardAdapter(
    private val onOpenBook: (BookMeta) -> Unit,
    private val onMoreClicked: (BookMeta, View) -> Unit
) : ListAdapter<BookMeta, BookCardAdapter.VH>(DIFF) {

    var growthStyle: String = "C"
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    var customGrowthResolver: ((Int) -> Bitmap?)? = null

    fun refreshGrowthArt() {
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemBookCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    inner class VH(private val b: ItemBookCardBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: BookMeta) {
            val stage = GrowthArt.stageIndex(item.progressPercent, item.readUnitCount, item.unitCount)
            val customBmp = customGrowthResolver?.invoke(stage)
            if (customBmp != null && !customBmp.isRecycled) {
                b.ivBookGrowth.setImageBitmap(customBmp)
            } else {
                b.ivBookGrowth.setImageResource(
                    GrowthArt.drawableFor(growthStyle, item.progressPercent, item.readUnitCount, item.unitCount)
                )
            }
            b.tvBookTitle.text = item.title
            b.tvBookSubtitle.text = item.subtitle.ifBlank {
                if (item.unitCount > 0) "共 ${item.unitCount} 节 · 知枝离线学习手册" else "离线 HTML 学习手册"
            }
            b.tvSampleTag.visibility = if (item.isSample) View.VISIBLE else View.GONE

            val completed = GrowthArt.isCompleted(item.progressPercent, item.readUnitCount, item.unitCount)
            val shownPct = GrowthArt.displayPercent(item.progressPercent, item.readUnitCount, item.unitCount)
            b.pbBookProgress.progress = shownPct
            b.tvBookProgress.text = when {
                completed && item.unitCount > 0 -> "✓ 已学完 · ${item.readUnitCount}/${item.unitCount}"
                completed -> "✓ 已学完 100%"
                item.unitCount > 0 -> "已读 ${shownPct}% · ${item.readUnitCount}/${item.unitCount}"
                else -> "已读 ${shownPct}%"
            }

            val markCount = item.highlightCount + item.strokeCount
            b.tvBookCounters.text = buildList {
                if (markCount > 0) add("$markCount 勾画")
                if (item.noteCount > 0) add("${item.noteCount} 批注")
            }.joinToString(" · ").ifEmpty { "暂无勾画" }

            b.root.setOnClickListener { onOpenBook(item) }
            b.btnCardMore.setOnClickListener { onMoreClicked(item, b.btnCardMore) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<BookMeta>() {
            override fun areItemsTheSame(oldItem: BookMeta, newItem: BookMeta): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: BookMeta, newItem: BookMeta): Boolean =
                oldItem == newItem
        }
    }
}

package org.fcitx.fcitx5.android.ui.main

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import org.fcitx.fcitx5.android.input.PanelActions

/** Lets the user choose and reorder the buttons shown in the one-handed side panel. */
object PanelEditorDialog {

    fun show(context: Context) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val enabled = PanelActions.enabledIds()
        val order = (enabled + PanelActions.all.map { it.id }.filter { it !in enabled }).toMutableList()
        val on = enabled.toMutableSet()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(8), dp(8))
        }

        fun render() {
            container.removeAllViews()
            order.forEachIndexed { index, id ->
                val action = PanelActions.byId(id) ?: return@forEachIndexed
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                row.addView(
                    CheckBox(context).apply {
                        text = action.label
                        isChecked = id in on
                        setOnCheckedChangeListener { _, checked ->
                            if (checked) on.add(id) else on.remove(id)
                        }
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                fun arrow(label: String, enabledArrow: Boolean, delta: Int) = TextView(context).apply {
                    text = label
                    textSize = 22f
                    gravity = Gravity.CENTER
                    alpha = if (enabledArrow) 1f else 0.25f
                    isClickable = enabledArrow
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                    setOnClickListener {
                        val to = index + delta
                        val tmp = order[index]
                        order[index] = order[to]
                        order[to] = tmp
                        render()
                    }
                }
                row.addView(arrow("↑", index > 0, -1))
                row.addView(arrow("↓", index < order.size - 1, 1))
                container.addView(row)
            }
        }
        render()

        AlertDialog.Builder(context)
            .setTitle("单手模式侧边栏按键")
            .setView(ScrollView(context).apply { addView(container) })
            .setPositiveButton("保存") { _, _ ->
                PanelActions.save(order.filter { it in on })
            }
            .setNeutralButton("恢复默认") { _, _ ->
                PanelActions.save(PanelActions.DEFAULT.split(','))
            }
            .setNegativeButton("取消", null)
            .show()
    }
}

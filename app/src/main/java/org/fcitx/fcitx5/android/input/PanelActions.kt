package org.fcitx.fcitx5.android.input

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs

/** Buttons that can be placed in the one-handed side panel. */
object PanelActions {
    class Action(val id: String, val label: String, val icon: Int)

    // icon == 0 means a text button
    val all = listOf(
        Action("clipboard", "剪贴板 Clipboard", R.drawable.ic_clipboard),
        Action("hanhant", "简繁切换 Hans/Hant", 0),
        Action("resize", "调整大小 Resize", R.drawable.ic_baseline_tune_24),
        Action("handwriting", "手写开关 Handwriting", R.drawable.ic_edit_pen),
        Action("cursor", "光标 Cursor", R.drawable.ic_cursor_move),
        Action("undo", "撤销 Undo", R.drawable.ic_baseline_undo_24),
        Action("redo", "重做 Redo", R.drawable.ic_baseline_redo_24),
        Action("swap", "切换左右 Switch side", R.drawable.ic_swap_horiz),
        Action("full", "恢复全宽 Full width", R.drawable.ic_fullscreen),
        Action("more", "更多 More", R.drawable.ic_baseline_more_horiz_24),
        Action("hide", "收起键盘 Hide", R.drawable.ic_baseline_arrow_drop_down_24)
    )

    const val DEFAULT = "clipboard,hanhant,cursor,undo,redo,resize,handwriting,swap,full,more"

    fun byId(id: String): Action? = all.firstOrNull { it.id == id }

    fun stored(): String = try {
        AppPrefs.getInstance().internal.panelButtons.getValue()
    } catch (_: Throwable) {
        DEFAULT
    }

    /** enabled action ids in the user's order */
    fun enabledIds(): List<String> =
        stored().split(',').map { it.trim() }.filter { id -> byId(id) != null }.distinct()

    fun save(ids: List<String>) {
        AppPrefs.getInstance().internal.panelButtons.setValue(ids.joinToString(","))
    }
}

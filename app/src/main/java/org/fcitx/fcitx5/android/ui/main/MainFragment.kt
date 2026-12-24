/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import androidx.preference.PreferenceCategory
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.ui.common.PaddingPreferenceFragment
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.utils.Const
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.item
import org.fcitx.fcitx5.android.utils.navigateWithAnim

class MainFragment : PaddingPreferenceFragment() {

    override fun onViewCreated(
        view: View, savedInstanceState: Bundle?
    ) {
        super.onViewCreated(view, savedInstanceState)
        // AboutMenuProvider is tied to viewLifecycleOwner, so the about menu items
        // are automatically shown when this Fragment is visible and removed when it's not
        requireActivity().addMenuProvider(
            AboutMenuProvider(), viewLifecycleOwner, Lifecycle.State.STARTED
        )
    }

    private inner class AboutMenuProvider : MenuProvider {
        override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
            menu.item(R.string.faq) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Const.faqUrl)))
            }
            menu.item(R.string.developer) {
                navigateWithAnim(SettingsRoute.Developer)
            }
            menu.item(R.string.about) {
                navigateWithAnim(SettingsRoute.About)
            }
        }

        override fun onMenuItemSelected(menuItem: MenuItem): Boolean = false
    }

    private fun PreferenceCategory.addDestinationPreference(
        @StringRes title: Int,
        @DrawableRes icon: Int,
        route: SettingsRoute
    ) {
        addPreference(title, icon = icon) {
            navigateWithAnim(route)
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()).apply {
            addCategory("AshBoard") {
                addPreference(
                    androidx.preference.ListPreference(requireContext()).apply {
                        key = "ash_language_ui"
                        isPersistent = false
                        title = "Language / 语言"
                        setIcon(R.drawable.ic_baseline_language_24)
                        entries = arrayOf("跟随系统 / System", "简体中文", "繁體中文", "English")
                        entryValues = arrayOf("", "zh-CN", "zh-TW", "en")
                        value = org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.appLanguage.getValue()
                        summaryProvider = androidx.preference.ListPreference.SimpleSummaryProvider.getInstance()
                        setOnPreferenceChangeListener { _, newValue ->
                            val tag = newValue as String
                            org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.appLanguage.setValue(tag)
                            androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(
                                androidx.core.os.LocaleListCompat.forLanguageTags(tag)
                            )
                            androidx.appcompat.app.AlertDialog.Builder(requireContext())
                                .setTitle("需要重启 / Restart needed")
                                .setMessage("输入法里的菜单（如「更多」里的内容）要重启 AshBoard 后才会切换语言。现在重启吗？")
                                .setPositiveButton("立即重启") { _, _ ->
                                    val ctx = requireContext().applicationContext
                                    val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                                    if (launch != null) {
                                        launch.addFlags(
                                            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                                android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK
                                        )
                                        ctx.startActivity(launch)
                                    }
                                    android.os.Process.killProcess(android.os.Process.myPid())
                                }
                                .setNegativeButton("稍后", null)
                                .show()
                            true
                        }
                    }
                )
            }
            addCategory("AshBoard 单手模式 / One-handed") {
                addPreference(
                    androidx.preference.Preference(requireContext()).apply {
                        key = "ash_panel_buttons_ui"
                        isPersistent = false
                        title = "侧边栏按键"
                        summary = "选择单手模式侧边栏显示哪些按键，并调整顺序"
                        setOnPreferenceClickListener {
                            PanelEditorDialog.show(requireContext())
                            true
                        }
                    }
                )
            }
            addCategory("AshBoard 键盘手感 / Feel") {
                addPreference(
                    androidx.preference.ListPreference(requireContext()).apply {
                        key = "ash_space_swipe_ui"
                        isPersistent = false
                        title = "空格滑动移动光标的灵敏度"
                        summary = "改后需要重新打开键盘生效"
                        entries = arrayOf("高（滑一点就动）", "标准", "低（要滑远一点）", "很低")
                        entryValues = arrayOf("12", "24", "36", "52")
                        value = org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.spaceSwipeDp.getValue().toString()
                        setOnPreferenceChangeListener { _, newValue ->
                            org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.spaceSwipeDp.setValue((newValue as String).toInt())
                            true
                        }
                    }
                )
            }
            addCategory("AshBoard 手写 / Handwriting") {
                addPreference(
                    androidx.preference.ListPreference(requireContext()).apply {
                        key = "ash_slide_mode_ui"
                        isPersistent = false
                        title = "字母键上滑动"
                        entries = arrayOf("滑行输入", "手写输入", "关闭")
                        entryValues = arrayOf("2", "1", "0")
                        value = org.fcitx.fcitx5.android.input.handwriting.HandwritingState.mode().toString()
                        summaryProvider = androidx.preference.ListPreference.SimpleSummaryProvider.getInstance()
                        setOnPreferenceChangeListener { _, newValue ->
                            org.fcitx.fcitx5.android.input.handwriting.HandwritingState.set((newValue as String).toInt())
                            true
                        }
                    }
                )
                addPreference(
                    androidx.preference.SwitchPreferenceCompat(requireContext()).apply {
                        key = "ash_stroke_filter_ui"
                        isPersistent = false
                        title = "笔画筛选"
                        summary = "手写模式下，打完拼音后画目标字的前几笔来筛选候选字"
                        isChecked = org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.strokeFilter.getValue()
                        setOnPreferenceChangeListener { _, newValue ->
                            org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.strokeFilter.setValue(newValue as Boolean)
                            if (newValue == false) org.fcitx.fcitx5.android.input.stroke.StrokeFilter.clear()
                            true
                        }
                    }
                )
                addPreference(
                    androidx.preference.ListPreference(requireContext()).apply {
                        key = "ash_stroke_min_ui"
                        isPersistent = false
                        title = "笔画灵敏度"
                        summary = "画多长才算一笔：越高越容易被认成笔画，越低越不容易误触"
                        entries = arrayOf("高（约 0.4 厘米）", "标准（约 0.6 厘米）", "低（约 0.9 厘米）")
                        entryValues = arrayOf("14", "20", "28")
                        value = org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.strokeMinDp.getValue().toString()
                        setOnPreferenceChangeListener { _, newValue ->
                            org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.strokeMinDp.setValue((newValue as String).toInt())
                            true
                        }
                    }
                )
                addPreference(
                    androidx.preference.ListPreference(requireContext()).apply {
                        key = "ash_handwriting_model_ui"
                        isPersistent = false
                        title = "手写识别语言"
                        entries = arrayOf("繁體中文（台灣）", "粵語（香港）", "简体中文")
                        entryValues = arrayOf("zh-Hant-TW", "yue-Hant-HK", "zh-Hans-CN")
                        value = org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.handwritingModel.getValue()
                        summaryProvider = androidx.preference.ListPreference.SimpleSummaryProvider.getInstance()
                        setOnPreferenceChangeListener { _, newValue ->
                            org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.handwritingModel.setValue(newValue as String)
                            true
                        }
                    }
                )
            }
            addCategory("AshBoard 打字 / Typing") {
                addPreference(
                    androidx.preference.SwitchPreferenceCompat(requireContext()).apply {
                        key = "ash_typo_assist_ui"
                        isPersistent = false
                        title = "触摸纠错建议"
                        summary = "根据按键落点，在候选栏提示「可能想打」的词（带 ≈ 标记）"
                        isChecked = org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.typoAssist.getValue()
                        setOnPreferenceChangeListener { _, newValue ->
                            org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.typoAssist.setValue(newValue as Boolean)
                            true
                        }
                    }
                )
                addPreference(
                    androidx.preference.SwitchPreferenceCompat(requireContext()).apply {
                        key = "ash_learn_touch_ui"
                        isPersistent = false
                        title = "学习我的打字习惯"
                        summary = "自动记住你手指偏左/偏下的习惯，校正按键判定（只存在本机）"
                        isChecked = org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.learnTouchHabit.getValue()
                        setOnPreferenceChangeListener { _, newValue ->
                            org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.learnTouchHabit.setValue(newValue as Boolean)
                            true
                        }
                    }
                )
                addPreference(
                    androidx.preference.Preference(requireContext()).apply {
                        key = "ash_reset_touch_ui"
                        isPersistent = false
                        title = "重置打字习惯"
                        summary = "清除已学到的按键偏移"
                        setOnPreferenceClickListener {
                            org.fcitx.fcitx5.android.input.typo.TouchBias.reset()
                            android.widget.Toast.makeText(requireContext(), "已重置", android.widget.Toast.LENGTH_SHORT).show()
                            true
                        }
                    }
                )
            }
            addCategory("Fcitx") {
                addDestinationPreference(
                    R.string.global_options,
                    R.drawable.ic_baseline_tune_24,
                    SettingsRoute.GlobalConfig
                )
                addDestinationPreference(
                    R.string.input_methods,
                    R.drawable.ic_baseline_language_24,
                    SettingsRoute.InputMethodList
                )
                addDestinationPreference(
                    R.string.addons,
                    R.drawable.ic_baseline_extension_24,
                    SettingsRoute.AddonList
                )
            }
            addCategory("Android") {
                addDestinationPreference(
                    R.string.theme,
                    R.drawable.ic_baseline_palette_24,
                    SettingsRoute.Theme
                )
                addDestinationPreference(
                    R.string.virtual_keyboard,
                    R.drawable.ic_baseline_keyboard_24,
                    SettingsRoute.VirtualKeyboard
                )
                addDestinationPreference(
                    R.string.candidates_window,
                    R.drawable.ic_baseline_list_alt_24,
                    SettingsRoute.CandidatesWindow
                )
                addDestinationPreference(
                    R.string.clipboard,
                    R.drawable.ic_clipboard,
                    SettingsRoute.Clipboard
                )
                addDestinationPreference(
                    R.string.emoji_and_symbols,
                    R.drawable.ic_baseline_emoji_symbols_24,
                    SettingsRoute.Symbol
                )
                addDestinationPreference(
                    R.string.plugins,
                    R.drawable.ic_baseline_android_24,
                    SettingsRoute.Plugin
                )
                addDestinationPreference(
                    R.string.advanced,
                    R.drawable.ic_baseline_more_horiz_24,
                    SettingsRoute.Advanced
                )
            }
        }
    }
}
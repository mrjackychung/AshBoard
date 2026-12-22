/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.input

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.Point
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.ImageView
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.core.view.updateLayoutParams
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.daemon.FcitxConnection
import org.fcitx.fcitx5.android.daemon.launchOnReady
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceProvider
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemeManager
import org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcaster
import org.fcitx.fcitx5.android.input.broadcast.PreeditEmptyStateComponent
import org.fcitx.fcitx5.android.input.broadcast.PunctuationComponent
import org.fcitx.fcitx5.android.input.broadcast.ReturnKeyDrawableComponent
import org.fcitx.fcitx5.android.input.candidates.horizontal.HorizontalCandidateComponent
import org.fcitx.fcitx5.android.input.keyboard.CommonKeyActionListener
import org.fcitx.fcitx5.android.input.keyboard.KeyboardHeightPercentBase.DisplayMetrics
import org.fcitx.fcitx5.android.input.keyboard.KeyboardHeightPercentBase.RealSize
import org.fcitx.fcitx5.android.input.keyboard.KeyboardWindow
import org.fcitx.fcitx5.android.input.picker.emojiPicker
import org.fcitx.fcitx5.android.input.picker.emoticonPicker
import org.fcitx.fcitx5.android.input.picker.symbolPicker
import org.fcitx.fcitx5.android.input.popup.PopupComponent
import org.fcitx.fcitx5.android.input.preedit.PreeditComponent
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.fcitx.fcitx5.android.utils.unset
import org.fcitx.fcitx5.android.utils.windowManager
import org.mechdancer.dependency.DynamicScope
import org.mechdancer.dependency.manager.wrapToUniqueComponent
import org.mechdancer.dependency.plusAssign
import splitties.dimensions.dp
import splitties.views.dsl.constraintlayout.above
import splitties.views.dsl.constraintlayout.below
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.centerHorizontally
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.endToStartOf
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.startToEndOf
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.imageDrawable
import org.fcitx.fcitx5.android.input.handwriting.HandwritingFrame
import org.fcitx.fcitx5.android.input.handwriting.InkRecognizerHelper
import org.fcitx.fcitx5.android.input.bar.ui.ToolButton
import org.fcitx.fcitx5.android.input.clipboard.ClipboardWindow
import timber.log.Timber

@SuppressLint("ViewConstructor")
class InputView(
    service: FcitxInputMethodService,
    fcitx: FcitxConnection,
    theme: Theme
) : BaseInputView(service, fcitx, theme) {

    private val keyBorder by ThemeManager.prefs.keyBorder

    private val customBackground = imageView {
        scaleType = ImageView.ScaleType.CENTER_CROP
    }

    private val placeholderOnClickListener = OnClickListener { }

    // use clickable view as padding, so MotionEvent can be split to padding view and keyboard view
    private val leftPaddingSpace = view(::View) {
        setOnClickListener(placeholderOnClickListener)
    }
    private val rightPaddingSpace = view(::View) {
        setOnClickListener(placeholderOnClickListener)
    }
    private val bottomPaddingSpace = view(::View) {
        // height as keyboardBottomPadding
        // bottomMargin as WindowInsets (Navigation Bar) offset
        setOnClickListener(placeholderOnClickListener)
    }

    private val oneHandedListener = OneHandedMode.Listener { updateKeyboardSize() }

    private val uiTheme: Theme = theme

    private val handwritingFrame = HandwritingFrame(
        context,
        theme,
        InkRecognizerHelper(context) { org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.handwritingModel.getValue() },
        { org.fcitx.fcitx5.android.input.handwriting.HandwritingState.mode() },
        { text -> service.commitText(text) },
        { previous, next ->
            service.currentInputConnection?.let { ic ->
                ic.beginBatchEdit()
                ic.deleteSurroundingText(previous.length, 0)
                ic.commitText(next, 1)
                ic.endBatchEdit()
            }
        },
        { fcitx.runImmediately { inputMethodEntryCached.languageCode.startsWith("zh") } },
        { letters -> fcitx.launchOnReady { api -> for (c in letters) api.sendKey(c) } },
        { n -> fcitx.launchOnReady { api -> repeat(n) { api.sendKey("BackSpace") } } },
        {
            org.fcitx.fcitx5.android.data.prefs.AppPrefs.getInstance().internal.strokeFilter.getValue() &&
            fcitx.runImmediately {
                inputMethodEntryCached.languageCode.startsWith("zh") &&
                    (inputPanelCached.preedit.strings.joinToString("").isNotEmpty() ||
                        clientPreeditCached.strings.joinToString("").isNotEmpty())
            }
        },
        { c ->
            val preedit = fcitx.runImmediately { inputPanelCached.preedit.strings.joinToString("") }
            org.fcitx.fcitx5.android.input.stroke.StrokeFilter.addStroke(c, context, fcitx, preedit)
        }
    ).apply { id = android.view.View.generateViewId() }

    private val oneHandedList = android.widget.LinearLayout(context).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        gravity = android.view.Gravity.CENTER
    }

    private val oneHandedPanel = android.widget.ScrollView(context).apply {
        visibility = GONE
        isVerticalScrollBarEnabled = false
        isFillViewport = true
        setOnClickListener(placeholderOnClickListener)
        addView(
            oneHandedList,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun panelLayoutParams() =
        android.widget.LinearLayout.LayoutParams(dp(40), dp(40)).apply { topMargin = dp(2) }

    private fun addPanelButton(icon: Int, desc: String, action: () -> Unit) {
        oneHandedList.addView(
            ToolButton(context, icon, uiTheme).apply {
                contentDescription = desc
                setOnClickListener { action() }
            },
            panelLayoutParams()
        )
    }

    private fun toggleChineseVariant() {
        fcitx.launchOnReady { api ->
            fun find(list: Array<org.fcitx.fcitx5.android.core.Action>?): org.fcitx.fcitx5.android.core.Action? {
                if (list == null) return null
                for (a in list) {
                    if (a.name == "chttrans") return a
                    find(a.menu)?.let { return it }
                }
                return null
            }
            val action = find(api.statusAreaActionsCached)
            if (action != null) api.activateAction(action.id)
        }
    }

    private var panelConfig = ""

    private fun handwritingOn(): Boolean =
        org.fcitx.fcitx5.android.input.handwriting.HandwritingState.mode() !=
            org.fcitx.fcitx5.android.input.handwriting.HandwritingState.OFF

    private fun performPanelAction(id: String) {
        when (id) {
            "clipboard" -> windowManager.attachWindow(ClipboardWindow())
            "hanhant" -> toggleChineseVariant()
            "resize" -> showResizeOverlay()
            "swap" -> OneHandedMode.swapSide()
            "full" -> OneHandedMode.exit()
            "cursor" -> windowManager.attachWindow(
                org.fcitx.fcitx5.android.input.editing.TextEditingWindow()
            )
            "undo" -> service.sendCombinationKeyEvents(android.view.KeyEvent.KEYCODE_Z, ctrl = true)
            "redo" -> service.sendCombinationKeyEvents(
                android.view.KeyEvent.KEYCODE_Z, ctrl = true, shift = true
            )
            "handwriting" -> {
                val m = org.fcitx.fcitx5.android.input.handwriting.HandwritingState.cycle()
                android.widget.Toast.makeText(
                    context,
                    org.fcitx.fcitx5.android.input.handwriting.HandwritingState.label(m),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                kawaiiBar.refreshHandwritingButton()
                rebuildOneHandedPanel()
            }
            "more" -> windowManager.attachWindow(
                org.fcitx.fcitx5.android.input.status.StatusAreaWindow()
            )
            "hide" -> service.requestHideSelf(0)
        }
    }

    private var panelCols = 1
    private var hanHantView: android.widget.TextView? = null

    /** the script currently in use is bright, the other one is grey */
    private fun refreshHanHantLabel(actions: Array<org.fcitx.fcitx5.android.core.Action>? = null) {
        val tv = hanHantView ?: return
        val traditional = try {
            if (actions != null) {
                org.fcitx.fcitx5.android.input.typo.SimpTrad.converterOn(actions)
            } else {
                fcitx.runImmediately {
                    org.fcitx.fcitx5.android.input.typo.SimpTrad.converterOn(statusAreaActionsCached)
                }
            }
        } catch (_: Throwable) {
            false
        }
        val bright = uiTheme.altKeyTextColor
        val grey = (bright and 0x00ffffff) or 0x59000000
        val sp = android.text.SpannableString("简繁")
        sp.setSpan(
            android.text.style.ForegroundColorSpan(if (traditional) grey else bright),
            0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sp.setSpan(
            android.text.style.ForegroundColorSpan(if (traditional) bright else grey),
            1, 2, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        tv.text = sp
    }

    private fun makePanelView(action: PanelActions.Action): android.view.View {
        val id = action.id
        return if (action.icon == 0) {
            android.widget.TextView(context).apply {
                textSize = 14f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = android.view.Gravity.CENTER
                setTextColor(uiTheme.altKeyTextColor)
                contentDescription = action.label
                isClickable = true
                background = org.fcitx.fcitx5.android.utils.circlePressHighlightDrawable(
                    uiTheme.keyPressHighlightColor
                )
                setOnClickListener {
                    performPanelAction(id)
                    // the engine updates its state asynchronously
                    postDelayed({ refreshHanHantLabel() }, 300)
                }
                hanHantView = this
                refreshHanHantLabel()
            }
        } else {
            ToolButton(context, action.icon, uiTheme).apply {
                contentDescription = action.label
                if (id == "handwriting") alpha = if (handwritingOn()) 1f else 0.35f
                setOnClickListener { performPanelAction(id) }
            }
        }
    }

    private fun rebuildOneHandedPanel() {
        panelConfig = PanelActions.stored()
        oneHandedList.removeAllViews()
        val items = PanelActions.enabledIds().mapNotNull { PanelActions.byId(it) }
        for (chunk in items.chunked(panelCols.coerceAtLeast(1))) {
            val row = android.widget.LinearLayout(context).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER
            }
            for (action in chunk) row.addView(makePanelView(action), panelLayoutParams())
            oneHandedList.addView(
                row,
                android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private val resizeOverlay = ResizeOverlay(
        context,
        uiTheme,
        { keyboardHeightPx },
        { org.fcitx.fcitx5.android.input.handwriting.HandwritingState.enabled() },
        {
            val on = org.fcitx.fcitx5.android.input.handwriting.HandwritingState.toggle()
            kawaiiBar.refreshHandwritingButton()
            android.widget.Toast.makeText(
                context, if (on) "手写已开启" else "手写已关闭", android.widget.Toast.LENGTH_SHORT
            ).show()
        },
        { if (OneHandedMode.mode == OneHandedMode.OFF) OneHandedMode.enter() else OneHandedMode.swapSide() },
        {
            hideResizeOverlay()
            windowManager.attachWindow(org.fcitx.fcitx5.android.input.status.StatusAreaWindow())
        },
        { hideResizeOverlay() }
    ).apply { visibility = GONE }

    fun showResizeOverlay() {
        resizeOverlay.refreshLabels()
        resizeOverlay.visibility = VISIBLE
        resizeOverlay.bringToFront()
    }

    fun hideResizeOverlay() {
        resizeOverlay.visibility = GONE
    }

    private val scope = DynamicScope()
    private val broadcaster = InputBroadcaster()
    private val popup = PopupComponent()
    private val punctuation = PunctuationComponent()
    private val returnKeyDrawable = ReturnKeyDrawableComponent()
    private val preeditEmptyState = PreeditEmptyStateComponent()
    private val preedit = PreeditComponent()
    private val commonKeyActionListener = CommonKeyActionListener()
    private val windowManager = InputWindowManager()
    private val kawaiiBar = KawaiiBarComponent()
    private val horizontalCandidate = HorizontalCandidateComponent()
    private val keyboardWindow = KeyboardWindow()
    private val symbolPicker = symbolPicker()
    private val emojiPicker = emojiPicker()
    private val emoticonPicker = emoticonPicker()

    private fun setupScope() {
        scope += this@InputView.wrapToUniqueComponent()
        scope += service.wrapToUniqueComponent()
        scope += fcitx.wrapToUniqueComponent()
        scope += theme.wrapToUniqueComponent()
        scope += themedContext.wrapToUniqueComponent()
        scope += broadcaster
        scope += popup
        scope += punctuation
        scope += returnKeyDrawable
        scope += preeditEmptyState
        scope += preedit
        scope += commonKeyActionListener
        scope += windowManager
        scope += kawaiiBar
        scope += horizontalCandidate
        broadcaster.onScopeSetupFinished(scope)
    }

    private val keyboardPrefs = AppPrefs.getInstance().keyboard

    private val focusChangeResetKeyboard by keyboardPrefs.focusChangeResetKeyboard

    private val keyboardHeightPercent = keyboardPrefs.keyboardHeightPercent
    private val keyboardHeightPercentLandscape = keyboardPrefs.keyboardHeightPercentLandscape
    private val keyboardSidePadding = keyboardPrefs.keyboardSidePadding
    private val keyboardSidePaddingLandscape = keyboardPrefs.keyboardSidePaddingLandscape
    private val keyboardBottomPadding = keyboardPrefs.keyboardBottomPadding
    private val keyboardBottomPaddingLandscape = keyboardPrefs.keyboardBottomPaddingLandscape

    private val advancedPrefs = AppPrefs.getInstance().advanced
    private val keyboardHeightPercentBase = advancedPrefs.keyboardHeightPercentBase

    private val keyboardSizePrefs = listOf(
        keyboardHeightPercent,
        keyboardHeightPercentLandscape,
        keyboardSidePadding,
        keyboardSidePaddingLandscape,
        keyboardBottomPadding,
        keyboardBottomPaddingLandscape,
        keyboardHeightPercentBase,
    )

    private val keyboardHeightPx: Int
        get() {
            val baseType = keyboardHeightPercentBase.getValue()
            val base = when (baseType) {
                DisplayMetrics -> resources.displayMetrics.heightPixels
                RealSize -> Point().also {
                    @Suppress("DEPRECATION")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        context.display
                    } else {
                        context.windowManager.defaultDisplay
                    }.getRealSize(it)
                }.y
            }
            val percent = when (resources.configuration.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> keyboardHeightPercentLandscape
                else -> keyboardHeightPercent
            }.getValue()
            Timber.d("keyboardHeightPx get(): baseType=${baseType}, base=${base}, percent=${percent}")
            return base * percent / 100
        }

    private val keyboardSidePaddingPx: Int
        get() {
            val value = when (resources.configuration.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> keyboardSidePaddingLandscape
                else -> keyboardSidePadding
            }.getValue()
            return dp(value)
        }

    private val keyboardBottomPaddingPx: Int
        get() {
            val value = when (resources.configuration.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> keyboardBottomPaddingLandscape
                else -> keyboardBottomPadding
            }.getValue()
            return dp(value)
        }

    @Keep
    private val onKeyboardSizeChangeListener = ManagedPreferenceProvider.OnChangeListener { key ->
        if (keyboardSizePrefs.any { it.key == key }) {
            updateKeyboardSize()
        }
    }

    val keyboardView: View

    init {
        // MUST call before any operation
        setupScope()

        // restore punctuation mapping in case of InputView recreation
        fcitx.launchOnReady {
            punctuation.updatePunctuationMapping(it.statusAreaActionsCached)
        }

        // make sure KeyboardWindow's view has been created before it receives any broadcast
        windowManager.addEssentialWindow(keyboardWindow, createView = true)
        windowManager.addEssentialWindow(symbolPicker)
        windowManager.addEssentialWindow(emojiPicker)
        windowManager.addEssentialWindow(emoticonPicker)
        // show KeyboardWindow by default
        windowManager.attachWindow(KeyboardWindow)

        broadcaster.onImeUpdate(fcitx.runImmediately { inputMethodEntryCached })

        customBackground.imageDrawable = theme.backgroundDrawable(keyBorder)

        keyboardView = constraintLayout {
            // allow MotionEvent to be delivered to keyboard while pressing on padding views.
            // although it should be default for apps targeting Honeycomb (3.0, API 11) and higher,
            // but it's not the case on some devices ... just set it here
            isMotionEventSplittingEnabled = true
            add(customBackground, lParams {
                centerVertically()
                centerHorizontally()
            })
            add(kawaiiBar.view, lParams(matchParent, dp(KawaiiBarComponent.HEIGHT)) {
                topOfParent()
                centerHorizontally()
            })
            add(leftPaddingSpace, lParams {
                below(kawaiiBar.view)
                startOfParent()
                bottomOfParent()
            })
            add(rightPaddingSpace, lParams {
                below(kawaiiBar.view)
                endOfParent()
                bottomOfParent()
            })
            handwritingFrame.addView(
                windowManager.view,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            add(handwritingFrame, lParams {
                below(kawaiiBar.view)
                above(bottomPaddingSpace)
                /**
                 * set start and end constrain in [updateKeyboardSize]
                 */
            })
            add(bottomPaddingSpace, lParams {
                startToEndOf(leftPaddingSpace)
                endToStartOf(rightPaddingSpace)
                bottomOfParent()
            })
            add(handwritingFrame.stripView, lParams(0, 0) {
                topToTop = kawaiiBar.view.id
                bottomToBottom = kawaiiBar.view.id
                startToEndOf(leftPaddingSpace)
                endToStartOf(rightPaddingSpace)
            })
            add(oneHandedPanel, lParams(dp(1), 0) {
                topToTop = kawaiiBar.view.id
                bottomToBottom = handwritingFrame.id
                endOfParent()
            })
            add(resizeOverlay, lParams(0, 0) {
                topToTop = kawaiiBar.view.id
                bottomToBottom = handwritingFrame.id
                startToEndOf(leftPaddingSpace)
                endToStartOf(rightPaddingSpace)
            })
        }

        updateKeyboardSize()

        add(preedit.ui.root, lParams(matchParent, wrapContent) {
            above(keyboardView)
            centerHorizontally()
        })
        add(keyboardView, lParams(matchParent, wrapContent) {
            centerHorizontally()
            bottomOfParent()
        })
        add(popup.root, lParams(matchParent, matchParent) {
            centerVertically()
            centerHorizontally()
        })

        keyboardPrefs.registerOnChangeListener(onKeyboardSizeChangeListener)
        advancedPrefs.registerOnChangeListener(onKeyboardSizeChangeListener)
        OneHandedMode.addListener(oneHandedListener)
        OneHandedMode.onResizeRequest = { showResizeOverlay() }
        rebuildOneHandedPanel()
    }

    private fun updateKeyboardSize() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val dm = resources.displayMetrics
        handwritingFrame.updateLayoutParams {
            height = (keyboardHeightPx * OneHandedMode.heightScale).toInt()
        }
        val liftPx = if (landscape) 0 else (dm.heightPixels * OneHandedMode.lift).toInt()
        bottomPaddingSpace.updateLayoutParams {
            height = keyboardBottomPaddingPx + liftPx
        }
        val sidePadding = keyboardSidePaddingPx
        val leftExtra = if (landscape) 0 else (dm.widthPixels * OneHandedMode.left).toInt()
        val rightExtra = if (landscape) 0 else (dm.widthPixels * OneHandedMode.right).toInt()
        val leftPad = sidePadding + leftExtra
        val rightPad = sidePadding + rightExtra
        if (leftPad == 0 && rightPad == 0) {
            // hide side padding space views when unnecessary
            leftPaddingSpace.visibility = GONE
            rightPaddingSpace.visibility = GONE
            handwritingFrame.updateLayoutParams<LayoutParams> {
                startToEnd = unset
                endToStart = unset
                startOfParent()
                endOfParent()
            }
        } else {
            leftPaddingSpace.visibility = VISIBLE
            rightPaddingSpace.visibility = VISIBLE
            leftPaddingSpace.updateLayoutParams {
                width = leftPad
            }
            rightPaddingSpace.updateLayoutParams {
                width = rightPad
            }
            handwritingFrame.updateLayoutParams<LayoutParams> {
                startToStart = unset
                endToEnd = unset
                startToEndOf(leftPaddingSpace)
                endToStartOf(rightPaddingSpace)
            }
        }
        val extra = maxOf(leftExtra, rightExtra)
        val panelOn = extra >= dp(44)
        if (panelOn) {
            oneHandedPanel.visibility = VISIBLE
            oneHandedPanel.updateLayoutParams<LayoutParams> {
                width = extra
                startToStart = unset
                endToEnd = unset
                if (rightExtra > leftExtra) endOfParent() else startOfParent()
            }
        } else {
            oneHandedPanel.visibility = GONE
        }
        val itemCount = PanelActions.enabledIds().size
        val cols = minOf(maxOf(1, (itemCount + 5) / 6), maxOf(1, extra / dp(42)))
        if (PanelActions.stored() != panelConfig || cols != panelCols) {
            panelCols = cols
            rebuildOneHandedPanel()
        }
        kawaiiBar.setOneHandedLayout(panelOn, PanelActions.enabledIds().toSet())
        kawaiiBar.refreshHandwritingButton()
        preedit.ui.root.setPadding(leftPad, 0, rightPad, 0)
        kawaiiBar.view.setPadding(leftPad, 0, rightPad, 0)
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        bottomPaddingSpace.updateLayoutParams<LayoutParams> {
            bottomMargin = getNavBarBottomInset(insets)
        }
        return insets
    }

    /**
     * called when [InputView] is about to show, or restart
     */
    fun startInput(info: EditorInfo, capFlags: CapabilityFlags, restarting: Boolean = false) {
        updateKeyboardSize()
        refreshHanHantLabel()
        broadcaster.onStartInput(info, capFlags)
        returnKeyDrawable.updateDrawableOnEditorInfo(info)
        if (focusChangeResetKeyboard || !restarting) {
            windowManager.attachWindow(KeyboardWindow)
        }
    }

    override fun onStartHandleFcitxEvent() {
        val inputPanelData = fcitx.runImmediately { inputPanelCached }
        val inputMethodEntry = fcitx.runImmediately { inputMethodEntryCached }
        val statusAreaActions = fcitx.runImmediately { statusAreaActionsCached }
        arrayOf(
            FcitxEvent.InputPanelEvent(inputPanelData),
            FcitxEvent.IMChangeEvent(inputMethodEntry),
            FcitxEvent.StatusAreaEvent(
                FcitxEvent.StatusAreaEvent.Data(statusAreaActions, inputMethodEntry)
            )
        ).forEach { handleFcitxEvent(it) }
    }

    override fun handleFcitxEvent(it: FcitxEvent<*>) {
        when (it) {
            is FcitxEvent.CandidateListEvent -> {
                broadcaster.onCandidateUpdate(it.data)
            }
            is FcitxEvent.ClientPreeditEvent -> {
                preeditEmptyState.updatePreeditEmptyState(clientPreedit = it.data)
                broadcaster.onClientPreeditUpdate(it.data)
            }
            is FcitxEvent.InputPanelEvent -> {
                preeditEmptyState.updatePreeditEmptyState(preedit = it.data.preedit)
                org.fcitx.fcitx5.android.input.typo.TypoAssist.onPreedit(
                    it.data.preedit.strings.joinToString("")
                )
                org.fcitx.fcitx5.android.input.stroke.StrokeFilter.onPreedit(
                    it.data.preedit.strings.joinToString("")
                )
                broadcaster.onInputPanelUpdate(it.data)
            }
            is FcitxEvent.IMChangeEvent -> {
                broadcaster.onImeUpdate(it.data)
            }
            is FcitxEvent.StatusAreaEvent -> {
                punctuation.updatePunctuationMapping(it.data.actions)
                broadcaster.onStatusAreaUpdate(it.data.actions)
                refreshHanHantLabel(it.data.actions)
            }
            else -> {}
        }
    }

    /** commit a "did you mean" suggestion, replacing the current pinyin preedit */
    fun commitSuggestion(text: String) {
        fcitx.launchOnReady { it.sendKey("Escape") }
        service.commitText(text)
    }

    fun updateSelection(start: Int, end: Int) {
        broadcaster.onSelectionUpdate(start, end)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun handleInlineSuggestions(response: InlineSuggestionsResponse): Boolean {
        return kawaiiBar.handleInlineSuggestions(response)
    }

    override fun onDetachedFromWindow() {
        OneHandedMode.removeListener(oneHandedListener)
        OneHandedMode.onResizeRequest = null
        advancedPrefs.unregisterOnChangeListener(onKeyboardSizeChangeListener)
        keyboardPrefs.unregisterOnChangeListener(onKeyboardSizeChangeListener)
        // clear DynamicScope, implies that InputView should not be attached again after detached.
        scope.clear()
        super.onDetachedFromWindow()
    }

}

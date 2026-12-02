package az.fadayat.voicetyping.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import az.fadayat.voicetyping.R
import az.fadayat.voicetyping.domain.TranscriptionLanguage
import az.fadayat.voicetyping.domain.TranscriptionMode
import az.fadayat.voicetyping.domain.TranscriptionResult
import java.util.Locale
import kotlin.math.abs

@SuppressLint("ViewConstructor")
internal class VoiceImeView(
    context: Context,
    onPrimaryAction: () -> Unit,
    private val onPrimaryPressStart: () -> Unit,
    private val onPrimaryPressEnd: () -> Unit,
    private val onPrimaryPressCancel: () -> Unit,
    onCancelAction: () -> Unit,
    onRetryLastRecording: () -> Unit,
    onUndoLastCommit: () -> Unit,
    onBackspace: () -> Unit,
    private val onBackspacePressStart: () -> Unit,
    private val onBackspacePressEnd: () -> Unit,
    onEnter: () -> Unit,
    private val onQuickText: (String) -> Unit,
    private val onMoveCursor: (Int) -> Unit,
    onCycleLanguage: () -> Unit,
    onToggleMode: () -> Unit,
    onToggleAutoReturn: () -> Unit,
    onSwitchBack: () -> Unit,
    onShowKeyboardPicker: () -> Unit,
    onQuickSwitchBack: () -> Unit = onSwitchBack,
    onSettings: () -> Unit,
) : LinearLayout(context) {
    private val palette = Palette.forContext(context)
    private val baseHorizontalPadding = dp(14)
    private val baseTopPadding = dp(10)
    private val baseBottomPadding = dp(14)
    private var lastPreviewRawText: String? = null
    private var lastPreviewAvailWidth: Int = -1
    private var handledPrimaryByTouch = false
    private var handledBackspaceByTouch = false
    private var handledSpaceByTouch = false

    private val languageChip = createChipButton(onCycleLanguage)
    private val modeChip = createChipButton(onToggleMode)
    private val autoReturnChip = createChipButton(onToggleAutoReturn)
    private val settingsButton = createChipButton(onSettings).apply {
        text = "⚙"
        textSize = 16f
        minimumWidth = dp(44)
        minWidth = dp(44)
        setPadding(0, 0, 0, 0)
        contentDescription = context.getString(R.string.ime_settings)
    }
    private val switchBackButton = createChipButton(onSwitchBack).apply {
        text = context.getString(R.string.ime_switch_back_short)
        minimumWidth = dp(48)
        minWidth = dp(48)
        setPadding(dp(8), 0, dp(8), 0)
        contentDescription = context.getString(R.string.ime_switch_back_description)
        setOnLongClickListener {
            onShowKeyboardPicker()
            true
        }
    }

    private val previewView = TextView(context).apply {
        setTextColor(palette.textSecondary)
        textSize = 13f
        minLines = LivePreviewTailFitter.DEFAULT_MAX_LINES
        maxLines = LivePreviewTailFitter.DEFAULT_MAX_LINES
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        visibility = View.GONE
    }

    private val statusView = TextView(context).apply {
        setTextColor(palette.textPrimary)
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private val timerView = TextView(context).apply {
        setTextColor(palette.recordingCrimson)
        textSize = 14f
        typeface = Typeface.MONOSPACE
        setPadding(dp(8), 0, 0, 0)
        visibility = View.GONE
    }

    private val waveformView = WaveformView(context).apply {
        setBarColor(palette.primary)
    }

    private val retryButton = Button(context).apply {
        text = context.getString(R.string.ime_retry_last_audio)
        textSize = 13f
        isAllCaps = false
        minimumHeight = dp(48)
        minHeight = dp(48)
        minimumWidth = 0
        setTextColor(Color.WHITE)
        background = interactivePillDrawable(palette.warningSurface, dp(14f))
        setPadding(dp(16), dp(8), dp(16), dp(8))
        setOnClickListener { onRetryLastRecording() }
        visibility = View.GONE
    }

    private val undoButton = Button(context).apply {
        text = context.getString(R.string.ime_undo)
        contentDescription = context.getString(R.string.ime_undo_description)
        textSize = 13f
        isAllCaps = false
        minimumHeight = dp(52)
        minHeight = dp(52)
        minimumWidth = dp(56)
        minWidth = dp(56)
        setTextColor(palette.textPrimary)
        background = interactivePillDrawable(palette.chipBg, dp(16f))
        setPadding(dp(12), 0, dp(12), 0)
        setOnClickListener { onUndoLastCommit() }
    }

    private val cancelButton = Button(context).apply {
        text = context.getString(R.string.ime_cancel)
        contentDescription = context.getString(R.string.ime_cancel_description)
        textSize = 14f
        isAllCaps = false
        minimumHeight = dp(52)
        minHeight = dp(52)
        minimumWidth = dp(64)
        setTextColor(palette.textPrimary)
        background = interactivePillDrawable(palette.chipBg, dp(16f))
        setPadding(dp(16), 0, dp(16), 0)
        setOnClickListener { onCancelAction() }
    }

    private val primaryButton = TouchKeyButton(context).apply {
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        isAllCaps = false
        minimumHeight = dp(52)
        minHeight = dp(52)
        minimumWidth = 0
        setTextColor(palette.primaryText)
        background = interactivePillDrawable(palette.primary, dp(18f))
        setOnClickListener {
            if (handledPrimaryByTouch) {
                handledPrimaryByTouch = false
                return@setOnClickListener
            }
            onPrimaryAction()
        }
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!view.isEnabled) return@setOnTouchListener false
                    view.isPressed = true
                    handledPrimaryByTouch = false
                    onPrimaryPressStart()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    handledPrimaryByTouch = true
                    onPrimaryPressEnd()
                    view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    handledPrimaryByTouch = false
                    onPrimaryPressCancel()
                    true
                }
                else -> false
            }
        }
    }

    private val backspaceButton = TouchKeyButton(context).apply {
        text = "⌫"
        contentDescription = context.getString(R.string.ime_backspace_description)
        textSize = 18f
        minimumHeight = dp(52)
        minHeight = dp(52)
        minimumWidth = dp(52)
        minWidth = dp(52)
        setTextColor(palette.textPrimary)
        background = interactivePillDrawable(palette.chipBg, dp(16f))
        setOnClickListener {
            if (handledBackspaceByTouch) {
                handledBackspaceByTouch = false
                return@setOnClickListener
            }
            onBackspace()
        }
        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!view.isEnabled) return@setOnTouchListener false
                    view.isPressed = true
                    handledBackspaceByTouch = false
                    onBackspacePressStart()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    handledBackspaceByTouch = true
                    onBackspacePressEnd()
                    view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    handledBackspaceByTouch = false
                    onBackspacePressEnd()
                    true
                }
                else -> false
            }
        }
    }

    private val enterButton = Button(context).apply {
        text = "↵"
        contentDescription = context.getString(R.string.ime_enter_description)
        textSize = 18f
        minimumHeight = dp(52)
        minHeight = dp(52)
        minimumWidth = dp(52)
        minWidth = dp(52)
        setTextColor(palette.textPrimary)
        background = interactivePillDrawable(palette.chipBg, dp(16f))
        setOnClickListener { onEnter() }
    }

    private val commaButton = createPunctuationButton(",", R.string.ime_punctuation_comma_description).apply {
        setOnLongClickListener {
            if (!isEnabled) return@setOnLongClickListener false
            onQuickSwitchBack()
            true
        }
    }
    private val periodButton = createPunctuationButton(".", R.string.ime_punctuation_period_description)
    private val questionButton = createPunctuationButton("?", R.string.ime_punctuation_question_description)
    private val exclamationButton = createPunctuationButton("!", R.string.ime_punctuation_exclamation_description)

    private val spaceButton = TouchKeyButton(context).apply {
        text = context.getString(R.string.ime_space_label)
        contentDescription = context.getString(R.string.ime_space_description)
        textSize = 13f
        isAllCaps = false
        minimumHeight = dp(44)
        minHeight = dp(44)
        minimumWidth = 0
        setTextColor(palette.textSecondary)
        background = interactivePillDrawable(palette.chipBg, dp(14f))
        setOnClickListener {
            if (handledSpaceByTouch) {
                handledSpaceByTouch = false
                return@setOnClickListener
            }
            onQuickText(" ")
        }

        val slopPx = dp(10f)
        val stepPx = dp(14f)
        var downX = 0f
        var lastStepX = 0f
        var didSwipe = false

        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!view.isEnabled) return@setOnTouchListener false
                    downX = event.x
                    lastStepX = event.x
                    didSwipe = false
                    handledSpaceByTouch = false
                    view.isPressed = true
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!didSwipe && abs(event.x - downX) >= slopPx) {
                        didSwipe = true
                        lastStepX = downX + if (event.x > downX) slopPx else -slopPx
                    }
                    if (didSwipe) {
                        while (event.x - lastStepX >= stepPx) {
                            onMoveCursor(1)
                            lastStepX += stepPx
                        }
                        while (event.x - lastStepX <= -stepPx) {
                            onMoveCursor(-1)
                            lastStepX -= stepPx
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    if (!didSwipe) {
                        handledSpaceByTouch = true
                        onQuickText(" ")
                        view.performClick()
                    }
                    didSwipe = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    didSwipe = false
                    true
                }
                else -> false
            }
        }
    }

    private val quickEditRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(commaButton, LayoutParams(dp(42), dp(44)).apply { marginEnd = dp(4) })
        addView(periodButton, LayoutParams(dp(42), dp(44)).apply { marginEnd = dp(4) })
        addView(spaceButton, LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) })
        addView(questionButton, LayoutParams(dp(42), dp(44)).apply { marginEnd = dp(4) })
        addView(exclamationButton, LayoutParams(dp(42), dp(44)))
    }

    private val passwordBackButton = Button(context).apply {
        text = context.getString(R.string.ime_switch_back)
        textSize = 15f
        isAllCaps = false
        minimumHeight = dp(52)
        minHeight = dp(52)
        minimumWidth = 0
        setTextColor(palette.primaryText)
        background = interactivePillDrawable(palette.primary, dp(16f))
        setOnClickListener { onSwitchBack() }
        visibility = View.GONE
    }

    private val leftChipGroup = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        addView(languageChip, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(4) })
        addView(modeChip, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(4) })
        addView(autoReturnChip, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)))
    }

    private val topBarContainer = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(leftChipGroup, LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
        addView(settingsButton, LayoutParams(dp(44), dp(48)).apply { marginEnd = dp(4) })
        addView(switchBackButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)))
    }

    internal val topBarView: LinearLayout get() = topBarContainer
    internal val leftChipGroupView: LinearLayout get() = leftChipGroup
    internal val languageChipView: Button get() = languageChip
    internal val modeChipView: Button get() = modeChip
    internal val autoReturnChipView: Button get() = autoReturnChip
    internal val settingsButtonView: Button get() = settingsButton
    internal val switchBackButtonView: Button get() = switchBackButton
    internal val commaButtonView: Button get() = commaButton

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(baseHorizontalPadding, baseTopPadding, baseHorizontalPadding, baseBottomPadding)
        background = GradientDrawable().apply {
            setColor(palette.surface)
            cornerRadii = floatArrayOf(dp(22f), dp(22f), dp(22f), dp(22f), 0f, 0f, 0f, 0f)
        }

        ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.setPadding(
                baseHorizontalPadding,
                baseTopPadding,
                baseHorizontalPadding,
                baseBottomPadding + navBottom,
            )
            insets
        }

        addView(topBarContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        addView(
            previewView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            },
        )
        previewView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val rawText = lastPreviewRawText ?: return@addOnLayoutChangeListener
            if (previewView.visibility != View.VISIBLE) return@addOnLayoutChangeListener
            val availWidth = previewAvailableWidth()
            if (availWidth > 0 && availWidth != lastPreviewAvailWidth) {
                applyFittedLivePreview(rawText)
            }
        }

        val statusRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(4))
            addView(statusView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            addView(timerView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        addView(statusRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        addView(
            waveformView,
            LayoutParams(LayoutParams.MATCH_PARENT, dp(28)).apply {
                bottomMargin = dp(8)
            },
        )

        addView(
            retryButton,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            },
        )

        val actionRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(undoButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(52)).apply { marginEnd = dp(6) })
            addView(cancelButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(52)).apply { marginEnd = dp(6) })
            addView(primaryButton, LayoutParams(0, dp(52), 1f))
            addView(backspaceButton, LayoutParams(dp(52), dp(52)).apply { marginStart = dp(6) })
            addView(enterButton, LayoutParams(dp(52), dp(52)).apply { marginStart = dp(6) })
            addView(passwordBackButton, LayoutParams(0, dp(52), 1f))
        }
        addView(actionRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(
            quickEditRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            },
        )

        render(VoiceImeUiState())
    }

    override fun onDetachedFromWindow() {
        keepScreenOn = false
        onBackspacePressEnd()
        onPrimaryPressCancel()
        super.onDetachedFromWindow()
    }

    fun render(state: VoiceImeUiState) {
        val busy = state.phase in setOf(
            VoiceImePhase.STARTING_MIC,
            VoiceImePhase.RECORDING,
            VoiceImePhase.PROCESSING,
        )
        keepScreenOn = busy

        languageChip.text = languageShortLabel(state.language, state.codeSwitchingEnglish)
        languageChip.contentDescription = context.getString(
            R.string.ime_language_chip_description,
            context.getString(state.language.labelResource),
        )
        languageChip.isEnabled = !busy

        modeChip.text = context.getString(
            when (state.mode) {
                TranscriptionMode.VERBATIM -> R.string.ime_mode_verbatim_short
                TranscriptionMode.SMART -> R.string.ime_mode_smart_short
            },
        )
        modeChip.contentDescription = context.getString(R.string.ime_mode_chip_description, modeChip.text)
        modeChip.isEnabled = !busy

        if (!state.autoReturnToPreviousKeyboard) {
            autoReturnChip.text = context.getString(R.string.ime_chip_stay)
            autoReturnChip.background = interactivePillDrawable(palette.activeChipBg, dp(12f))
            autoReturnChip.setTextColor(palette.activeChipText)
            autoReturnChip.contentDescription = context.getString(R.string.ime_auto_return_chip_off_description)
        } else {
            autoReturnChip.text = context.getString(R.string.ime_chip_auto_return)
            autoReturnChip.background = interactivePillDrawable(palette.chipBg, dp(12f))
            autoReturnChip.setTextColor(palette.textPrimary)
            autoReturnChip.contentDescription = context.getString(R.string.ime_auto_return_chip_on_description)
        }
        autoReturnChip.isEnabled = state.phase != VoiceImePhase.PASSWORD_BLOCKED
        autoReturnChip.alpha = if (autoReturnChip.isEnabled) 1f else 0.5f

        val showPreviewStrip = state.showLivePreview &&
            (state.phase == VoiceImePhase.RECORDING || state.phase == VoiceImePhase.PROCESSING)
        if (showPreviewStrip) {
            previewView.visibility = View.VISIBLE
            if (state.livePreviewText.isNotBlank()) {
                previewView.background = pillDrawable(palette.chipBg, dp(12f))
                previewView.setTextColor(palette.textPrimary)
                applyFittedLivePreview(state.livePreviewText)
            } else {
                lastPreviewRawText = null
                lastPreviewAvailWidth = -1
                previewView.text = ""
                previewView.background = null
            }
        } else {
            lastPreviewRawText = null
            lastPreviewAvailWidth = -1
            previewView.text = ""
            previewView.background = null
            previewView.visibility = View.GONE
        }

        statusView.text = statusMessage(state)
        statusView.setTextColor(
            when (state.phase) {
                VoiceImePhase.ERROR -> palette.errorColor
                VoiceImePhase.SUCCESS -> palette.successColor
                VoiceImePhase.PASSWORD_BLOCKED -> palette.warningText
                else -> palette.textPrimary
            },
        )

        if (state.phase == VoiceImePhase.RECORDING) {
            timerView.text = formatElapsed(state.elapsedSeconds)
            timerView.visibility = View.VISIBLE
        } else {
            timerView.visibility = View.GONE
        }

        when (state.phase) {
            VoiceImePhase.RECORDING -> {
                waveformView.setBarColor(palette.recordingCrimson)
                waveformView.setVisualState(WaveformView.Mode.RECORDING, state.audioLevel)
            }
            VoiceImePhase.STARTING_MIC, VoiceImePhase.PROCESSING -> {
                waveformView.setBarColor(palette.primary)
                waveformView.setVisualState(WaveformView.Mode.PROCESSING, 0f)
            }
            else -> {
                waveformView.setBarColor(palette.textMuted)
                waveformView.setVisualState(WaveformView.Mode.IDLE, 0f)
            }
        }

        retryButton.visibility = if (state.phase == VoiceImePhase.ERROR && state.canRetryLastRecording) {
            View.VISIBLE
        } else {
            View.GONE
        }

        if (state.phase == VoiceImePhase.PASSWORD_BLOCKED) {
            undoButton.visibility = View.GONE
            cancelButton.visibility = View.GONE
            primaryButton.visibility = View.GONE
            backspaceButton.visibility = View.GONE
            enterButton.visibility = View.GONE
            quickEditRow.visibility = View.GONE
            passwordBackButton.visibility = View.VISIBLE
        } else {
            passwordBackButton.visibility = View.GONE
            primaryButton.visibility = View.VISIBLE
            cancelButton.visibility = if (busy) View.VISIBLE else View.GONE
            undoButton.visibility = if (!busy && state.canUndoLastCommit) View.VISIBLE else View.GONE
            backspaceButton.visibility = if (!busy) View.VISIBLE else View.GONE
            enterButton.visibility = if (!busy) View.VISIBLE else View.GONE
            quickEditRow.visibility = View.VISIBLE

            val quickEnabled = !busy
            commaButton.isEnabled = quickEnabled
            periodButton.isEnabled = quickEnabled
            spaceButton.isEnabled = quickEnabled
            questionButton.isEnabled = quickEnabled
            exclamationButton.isEnabled = quickEnabled
            quickEditRow.alpha = if (quickEnabled) 1f else 0.4f

            when (state.actionType) {
                ImeActionType.SEND -> {
                    enterButton.text = "➤"
                    enterButton.contentDescription = context.getString(R.string.ime_action_send_description)
                    enterButton.background = interactivePillDrawable(palette.activeChipBg, dp(16f))
                    enterButton.setTextColor(palette.activeChipText)
                }
                ImeActionType.SEARCH -> {
                    enterButton.text = "⌕"
                    enterButton.contentDescription = context.getString(R.string.ime_action_search_description)
                    enterButton.background = interactivePillDrawable(palette.activeChipBg, dp(16f))
                    enterButton.setTextColor(palette.activeChipText)
                }
                ImeActionType.GO -> {
                    enterButton.text = "→"
                    enterButton.contentDescription = context.getString(R.string.ime_action_go_description)
                    enterButton.background = interactivePillDrawable(palette.activeChipBg, dp(16f))
                    enterButton.setTextColor(palette.activeChipText)
                }
                ImeActionType.DONE -> {
                    enterButton.text = "✓"
                    enterButton.contentDescription = context.getString(R.string.ime_action_done_description)
                    enterButton.background = interactivePillDrawable(palette.activeChipBg, dp(16f))
                    enterButton.setTextColor(palette.activeChipText)
                }
                ImeActionType.NEXT -> {
                    enterButton.text = "⇥"
                    enterButton.contentDescription = context.getString(R.string.ime_action_next_description)
                    enterButton.background = interactivePillDrawable(palette.chipBg, dp(16f))
                    enterButton.setTextColor(palette.textPrimary)
                }
                ImeActionType.NEWLINE -> {
                    enterButton.text = "↵"
                    enterButton.contentDescription = context.getString(R.string.ime_enter_description)
                    enterButton.background = interactivePillDrawable(palette.chipBg, dp(16f))
                    enterButton.setTextColor(palette.textPrimary)
                }
            }

            when (state.phase) {
                VoiceImePhase.STARTING_MIC -> {
                    primaryButton.text = context.getString(R.string.ime_starting_mic)
                    primaryButton.contentDescription = context.getString(R.string.ime_starting_mic)
                    primaryButton.setTextColor(palette.textSecondary)
                    primaryButton.background = interactivePillDrawable(palette.disabledButton, dp(18f))
                    primaryButton.isEnabled = true
                }
                VoiceImePhase.RECORDING -> {
                    primaryButton.text = context.getString(R.string.ime_stop)
                    primaryButton.contentDescription = context.getString(R.string.ime_stop_description)
                    primaryButton.setTextColor(Color.WHITE)
                    primaryButton.background = interactivePillDrawable(palette.recordingCrimson, dp(18f))
                    primaryButton.isEnabled = true
                }
                VoiceImePhase.PROCESSING -> {
                    primaryButton.text = context.getString(R.string.ime_processing)
                    primaryButton.contentDescription = context.getString(R.string.ime_processing)
                    primaryButton.setTextColor(palette.textSecondary)
                    primaryButton.background = interactivePillDrawable(palette.disabledButton, dp(18f))
                    primaryButton.isEnabled = false
                }
                else -> {
                    primaryButton.text = context.getString(R.string.ime_speak)
                    primaryButton.contentDescription = context.getString(R.string.ime_start_description)
                    primaryButton.setTextColor(palette.primaryText)
                    primaryButton.background = interactivePillDrawable(palette.primary, dp(18f))
                    primaryButton.isEnabled = true
                }
            }
        }
    }

    private fun previewAvailableWidth(): Int =
        (previewView.width - previewView.compoundPaddingLeft - previewView.compoundPaddingRight)
            .coerceAtLeast(0)

    private fun applyFittedLivePreview(rawText: String) {
        val availWidth = previewAvailableWidth()
        if (rawText == lastPreviewRawText && availWidth == lastPreviewAvailWidth) return
        lastPreviewRawText = rawText
        lastPreviewAvailWidth = availWidth
        val fitted = if (availWidth > 0) {
            LivePreviewTailFitter.fitTail(rawText) { candidate ->
                measurePreviewLineStarts(candidate, availWidth)
            }
        } else {
            LivePreviewTailFitter.fallbackTail(rawText)
        }
        if (previewView.text.toString() != fitted) {
            previewView.text = fitted
        }
    }

    private fun measurePreviewLineStarts(text: String, availWidth: Int): IntArray {
        if (text.isEmpty() || availWidth <= 0) return IntArray(0)
        val textDir = if (previewView.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            TextDirectionHeuristics.FIRSTSTRONG_RTL
        } else {
            TextDirectionHeuristics.FIRSTSTRONG_LTR
        }
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, previewView.paint, availWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(previewView.lineSpacingExtra, previewView.lineSpacingMultiplier)
            .setIncludePad(previewView.includeFontPadding)
            .setBreakStrategy(previewView.breakStrategy)
            .setHyphenationFrequency(previewView.hyphenationFrequency)
            .setTextDirection(textDir)
            .build()
        return IntArray(layout.lineCount) { lineIndex -> layout.getLineStart(lineIndex) }
    }

    private fun statusMessage(state: VoiceImeUiState): String = when (state.phase) {
        VoiceImePhase.IDLE -> context.getString(
            R.string.ime_ready_language,
            context.getString(state.language.labelResource),
        )
        VoiceImePhase.STARTING_MIC -> context.getString(R.string.ime_connecting)
        VoiceImePhase.RECORDING -> when (state.isLiveConnected) {
            true -> context.getString(R.string.ime_recording_live)
            false -> context.getString(R.string.ime_recording_batch)
            null -> context.getString(R.string.ime_recording)
        }
        VoiceImePhase.PROCESSING -> context.getString(R.string.ime_processing)
        VoiceImePhase.SUCCESS -> when (state.lastCommitRoute) {
            TranscriptionResult.Route.LIVE -> context.getString(R.string.ime_success_live)
            TranscriptionResult.Route.BATCH_TRANSCRIBE,
            TranscriptionResult.Route.BATCH_FLASH,
            -> context.getString(R.string.ime_success_batch)
            null -> context.getString(R.string.ime_success)
        }
        VoiceImePhase.PASSWORD_BLOCKED -> context.getString(R.string.ime_password_blocked)
        VoiceImePhase.ERROR -> when (state.error) {
            VoiceImeError.MIC_PERMISSION_SETTINGS -> context.getString(R.string.error_microphone_permission_settings)
            VoiceImeError.MIC_PERMISSION_RUNTIME -> context.getString(R.string.error_microphone_permission)
            VoiceImeError.API_KEY_MISSING -> context.getString(R.string.error_api_key_missing)
            VoiceImeError.RECORDING_START_FAILED -> context.getString(R.string.error_recording_start)
            VoiceImeError.NETWORK -> context.getString(R.string.error_network)
            VoiceImeError.SERVICE_DELAY -> context.getString(R.string.error_service_delay)
            VoiceImeError.COMMIT_FAILED -> context.getString(R.string.error_commit)
            VoiceImeError.SILENCE -> context.getString(R.string.error_silence)
            VoiceImeError.INVALID_API_KEY -> context.getString(R.string.error_api_key_invalid_short)
            VoiceImeError.QUOTA -> context.getString(R.string.error_quota)
            VoiceImeError.SERVICE_UNAVAILABLE -> context.getString(R.string.error_service_unavailable)
            VoiceImeError.TRANSCRIPTION_FAILED, null -> context.getString(R.string.error_transcription)
        }
    }

    private fun languageShortLabel(
        language: TranscriptionLanguage,
        codeSwitchingEnglish: Boolean,
    ): String = when (language) {
        TranscriptionLanguage.AUTO -> context.getString(R.string.ime_chip_auto)
        TranscriptionLanguage.AZERBAIJANI -> if (codeSwitchingEnglish) "AZ·EN" else "AZ"
        TranscriptionLanguage.ENGLISH -> "EN"
        TranscriptionLanguage.TURKISH -> if (codeSwitchingEnglish) "TR·EN" else "TR"
        TranscriptionLanguage.RUSSIAN -> if (codeSwitchingEnglish) "RU·EN" else "RU"
        TranscriptionLanguage.ARABIC -> if (codeSwitchingEnglish) "AR·EN" else "AR"
    }

    private fun formatElapsed(seconds: Int): String =
        String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)

    private fun createPunctuationButton(
        symbol: String,
        descriptionRes: Int,
    ): Button = Button(context).apply {
        text = symbol
        contentDescription = context.getString(descriptionRes)
        textSize = 16f
        isAllCaps = false
        minimumHeight = dp(44)
        minHeight = dp(44)
        minimumWidth = 0
        minWidth = 0
        setPadding(0, 0, 0, 0)
        setTextColor(palette.textPrimary)
        background = interactivePillDrawable(palette.chipBg, dp(14f))
        setOnClickListener { onQuickText(symbol) }
    }

    private class TouchKeyButton(context: Context) : Button(context) {
        override fun performClick(): Boolean = super.performClick()
    }

    private fun createChipButton(onClick: () -> Unit): Button = Button(context).apply {
        textSize = 12f
        isAllCaps = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        minHeight = dp(48)
        minimumWidth = 0
        minWidth = 0
        setTextColor(palette.textPrimary)
        background = interactivePillDrawable(palette.chipBg, dp(12f))
        setPadding(dp(8), 0, dp(8), 0)
        setOnClickListener { onClick() }
    }

    private fun interactivePillDrawable(color: Int, radiusPx: Float): Drawable =
        RippleDrawable(
            ColorStateList.valueOf(palette.ripple),
            pillDrawable(color, radiusPx),
            pillDrawable(Color.WHITE, radiusPx),
        )

    private fun pillDrawable(color: Int, radiusPx: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusPx
        }

    private fun dp(value: Int): Int = dp(value.toFloat()).toInt()

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private data class Palette(
        val surface: Int,
        val chipBg: Int,
        val activeChipBg: Int,
        val activeChipText: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val textMuted: Int,
        val primary: Int,
        val primaryText: Int,
        val recordingCrimson: Int,
        val successColor: Int,
        val errorColor: Int,
        val warningSurface: Int,
        val warningText: Int,
        val disabledButton: Int,
        val ripple: Int,
    ) {
        companion object {
            fun forContext(context: Context): Palette {
                val nightMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                val dark = nightMode == Configuration.UI_MODE_NIGHT_YES
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching {
                        return if (dark) {
                            Palette(
                                surface = context.getColor(android.R.color.system_neutral1_900),
                                chipBg = context.getColor(android.R.color.system_neutral2_800),
                                activeChipBg = context.getColor(android.R.color.system_accent1_800),
                                activeChipText = context.getColor(android.R.color.system_accent1_100),
                                textPrimary = context.getColor(android.R.color.system_neutral1_50),
                                textSecondary = context.getColor(android.R.color.system_neutral2_200),
                                textMuted = context.getColor(android.R.color.system_neutral2_400),
                                primary = context.getColor(android.R.color.system_accent1_200),
                                primaryText = context.getColor(android.R.color.system_accent1_900),
                                recordingCrimson = Color.rgb(229, 72, 77),
                                successColor = Color.rgb(70, 198, 133),
                                errorColor = Color.rgb(255, 135, 135),
                                warningSurface = Color.rgb(69, 43, 30),
                                warningText = Color.rgb(255, 190, 120),
                                disabledButton = context.getColor(android.R.color.system_neutral2_700),
                                ripple = Color.argb(48, 255, 255, 255),
                            )
                        } else {
                            Palette(
                                surface = context.getColor(android.R.color.system_neutral1_50),
                                chipBg = context.getColor(android.R.color.system_neutral2_100),
                                activeChipBg = context.getColor(android.R.color.system_accent1_100),
                                activeChipText = context.getColor(android.R.color.system_accent1_900),
                                textPrimary = context.getColor(android.R.color.system_neutral1_900),
                                textSecondary = context.getColor(android.R.color.system_neutral2_700),
                                textMuted = context.getColor(android.R.color.system_neutral2_500),
                                primary = context.getColor(android.R.color.system_accent1_600),
                                primaryText = Color.WHITE,
                                recordingCrimson = Color.rgb(211, 47, 47),
                                successColor = Color.rgb(29, 131, 82),
                                errorColor = Color.rgb(186, 26, 26),
                                warningSurface = Color.rgb(186, 86, 26),
                                warningText = Color.rgb(156, 75, 0),
                                disabledButton = context.getColor(android.R.color.system_neutral2_200),
                                ripple = Color.argb(34, 0, 0, 0),
                            )
                        }
                    }
                }
                return if (dark) {
                    Palette(
                        surface = Color.rgb(22, 24, 29),
                        chipBg = Color.rgb(36, 40, 49),
                        activeChipBg = Color.rgb(32, 58, 99),
                        activeChipText = Color.rgb(168, 206, 255),
                        textPrimary = Color.rgb(242, 244, 248),
                        textSecondary = Color.rgb(203, 210, 222),
                        textMuted = Color.rgb(122, 132, 148),
                        primary = Color.rgb(66, 133, 244),
                        primaryText = Color.WHITE,
                        recordingCrimson = Color.rgb(229, 72, 77),
                        successColor = Color.rgb(70, 198, 133),
                        errorColor = Color.rgb(255, 135, 135),
                        warningSurface = Color.rgb(69, 43, 30),
                        warningText = Color.rgb(255, 190, 120),
                        disabledButton = Color.rgb(55, 61, 74),
                        ripple = Color.argb(48, 255, 255, 255),
                    )
                } else {
                    Palette(
                        surface = Color.rgb(246, 244, 239),
                        chipBg = Color.rgb(230, 227, 219),
                        activeChipBg = Color.rgb(214, 227, 255),
                        activeChipText = Color.rgb(24, 62, 158),
                        textPrimary = Color.rgb(23, 25, 30),
                        textSecondary = Color.rgb(72, 79, 92),
                        textMuted = Color.rgb(138, 145, 158),
                        primary = Color.rgb(45, 91, 209),
                        primaryText = Color.WHITE,
                        recordingCrimson = Color.rgb(211, 47, 47),
                        successColor = Color.rgb(29, 131, 82),
                        errorColor = Color.rgb(186, 26, 26),
                        warningSurface = Color.rgb(186, 86, 26),
                        warningText = Color.rgb(156, 75, 0),
                        disabledButton = Color.rgb(164, 170, 181),
                        ripple = Color.argb(34, 0, 0, 0),
                    )
                }
            }
        }
    }
}

private val TranscriptionLanguage.labelResource: Int
    get() = when (this) {
        TranscriptionLanguage.AUTO -> R.string.language_auto
        TranscriptionLanguage.AZERBAIJANI -> R.string.language_azerbaijani
        TranscriptionLanguage.ENGLISH -> R.string.language_english
        TranscriptionLanguage.TURKISH -> R.string.language_turkish
        TranscriptionLanguage.RUSSIAN -> R.string.language_russian
        TranscriptionLanguage.ARABIC -> R.string.language_arabic
    }

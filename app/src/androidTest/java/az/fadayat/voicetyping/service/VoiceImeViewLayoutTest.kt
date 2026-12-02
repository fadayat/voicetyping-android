package az.fadayat.voicetyping.service

import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.view.View.MeasureSpec
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import az.fadayat.voicetyping.domain.TranscriptionLanguage
import az.fadayat.voicetyping.domain.TranscriptionMode
import java.util.Locale
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceImeViewLayoutTest {
    private val baseContext: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun topBarFitsAllFiveButtonsWithoutClippingAt360dpEnglishVerbatimAutoReturn() {
        layoutAndVerifyTopBar(
            locale = Locale.US,
            widthDp = 360,
            state = VoiceImeUiState(
                language = TranscriptionLanguage.AZERBAIJANI,
                codeSwitchingEnglish = true,
                mode = TranscriptionMode.VERBATIM,
                autoReturnToPreviousKeyboard = true,
            ),
            assertLeftChipsNoClip = true,
        )
    }

    @Test
    fun topBarFitsAllFiveButtonsWithoutClippingAt360dpAzerbaijaniVerbatimStay() {
        layoutAndVerifyTopBar(
            locale = Locale("az"),
            widthDp = 360,
            state = VoiceImeUiState(
                language = TranscriptionLanguage.AZERBAIJANI,
                codeSwitchingEnglish = true,
                mode = TranscriptionMode.VERBATIM,
                autoReturnToPreviousKeyboard = false,
            ),
            assertLeftChipsNoClip = true,
        )
    }

    @Test
    fun topBarPinsSettingsAndSwitchBackAt320dpSmart() {
        layoutAndVerifyTopBar(
            locale = Locale.US,
            widthDp = 320,
            state = VoiceImeUiState(
                language = TranscriptionLanguage.AZERBAIJANI,
                codeSwitchingEnglish = true,
                mode = TranscriptionMode.SMART,
                autoReturnToPreviousKeyboard = false,
            ),
            assertLeftChipsNoClip = true,
        )
    }

    @Test
    fun switchBackAndCommaInteractionsRouteToDirectSwitchAndPickerWithDisabledGuard() {
        var switchBackClicks = 0
        var pickerLongClicks = 0
        var quickSwitchLongClicks = 0
        val quickTexts = mutableListOf<String>()

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val imeView = createImeView(
                context = localizedContext(Locale.US),
                onQuickText = { quickTexts += it },
                onSwitchBack = { switchBackClicks += 1 },
                onShowKeyboardPicker = { pickerLongClicks += 1 },
                onQuickSwitchBack = { quickSwitchLongClicks += 1 },
            )
            measureAndLayout(imeView, widthDp = 360)

            assertTrue(imeView.switchBackButtonView.performClick())
            assertEquals(1, switchBackClicks)
            assertEquals(0, pickerLongClicks)

            assertTrue(imeView.switchBackButtonView.performLongClick())
            assertEquals(1, pickerLongClicks)
            assertEquals(1, switchBackClicks)

            assertTrue(imeView.commaButtonView.performClick())
            assertEquals(listOf(","), quickTexts)
            assertEquals(0, quickSwitchLongClicks)

            assertTrue(imeView.commaButtonView.performLongClick())
            assertEquals(1, quickSwitchLongClicks)
            assertEquals(listOf(","), quickTexts)

            imeView.render(VoiceImeUiState(phase = VoiceImePhase.RECORDING))
            assertFalse(imeView.commaButtonView.isEnabled)
            assertTrue(imeView.switchBackButtonView.isEnabled)
            assertFalse(imeView.commaButtonView.performLongClick())
            assertEquals(1, quickSwitchLongClicks)
        }
    }

    private fun layoutAndVerifyTopBar(
        locale: Locale,
        widthDp: Int,
        state: VoiceImeUiState,
        assertLeftChipsNoClip: Boolean,
    ) {
        val localized = localizedContext(locale)
        val density = localized.resources.displayMetrics.density
        val dp44 = (44f * density).toInt()
        val dp48 = (48f * density).toInt()

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val imeView = createImeView(context = localized)
            imeView.render(state)
            measureAndLayout(imeView, widthDp = widthDp)

            val topBar = imeView.topBarView
            val leftGroup = imeView.leftChipGroupView
            val languageChip = imeView.languageChipView
            val modeChip = imeView.modeChipView
            val autoReturnChip = imeView.autoReturnChipView
            val settingsButton = imeView.settingsButtonView
            val switchBackButton = imeView.switchBackButtonView

            assertEquals(View.VISIBLE, languageChip.visibility)
            assertEquals(View.VISIBLE, modeChip.visibility)
            assertEquals(View.VISIBLE, autoReturnChip.visibility)
            assertEquals(View.VISIBLE, settingsButton.visibility)
            assertEquals(View.VISIBLE, switchBackButton.visibility)

            assertTrue(
                "Expected settings width ~44dp ($dp44 px), got ${settingsButton.width}",
                abs(settingsButton.width - dp44) <= 1,
            )
            assertTrue(
                "Expected switchBack width >= 48dp ($dp48 px), got ${switchBackButton.width}",
                switchBackButton.width >= dp48 - 1,
            )
            assertTrue(
                "Expected settingsButton.right (${settingsButton.right}) <= switchBackButton.left (${switchBackButton.left})",
                settingsButton.right <= switchBackButton.left,
            )
            assertTrue(
                "Expected switchBackButton.right (${switchBackButton.right}) <= topBar.width (${topBar.width})",
                switchBackButton.right <= topBar.width,
            )

            if (assertLeftChipsNoClip) {
                assertTrue(languageChip.width > 0)
                assertTrue(modeChip.width > 0)
                assertTrue(autoReturnChip.width > 0)
                assertTrue(
                    "Expected autoReturnChip.right (${autoReturnChip.right}) <= leftGroup.width (${leftGroup.width})",
                    autoReturnChip.right <= leftGroup.width,
                )
                assertTrue(
                    "Expected leftGroup.right (${leftGroup.right}) <= settingsButton.left (${settingsButton.left})",
                    leftGroup.right <= settingsButton.left,
                )
            }
        }
    }

    private fun localizedContext(locale: Locale): Context {
        val config = Configuration(baseContext.resources.configuration).apply {
            setLocale(locale)
            fontScale = 1.0f
        }
        return baseContext.createConfigurationContext(config)
    }

    private fun measureAndLayout(view: View, widthDp: Int) {
        val widthPx = (widthDp * view.resources.displayMetrics.density).toInt()
        view.measure(
            MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    private fun createImeView(
        context: Context,
        onQuickText: (String) -> Unit = {},
        onSwitchBack: () -> Unit = {},
        onShowKeyboardPicker: () -> Unit = {},
        onQuickSwitchBack: () -> Unit = {},
    ): VoiceImeView = VoiceImeView(
        context = context,
        onPrimaryAction = {},
        onPrimaryPressStart = {},
        onPrimaryPressEnd = {},
        onPrimaryPressCancel = {},
        onCancelAction = {},
        onRetryLastRecording = {},
        onUndoLastCommit = {},
        onBackspace = {},
        onBackspacePressStart = {},
        onBackspacePressEnd = {},
        onEnter = {},
        onQuickText = onQuickText,
        onMoveCursor = {},
        onCycleLanguage = {},
        onToggleMode = {},
        onToggleAutoReturn = {},
        onSwitchBack = onSwitchBack,
        onShowKeyboardPicker = onShowKeyboardPicker,
        onQuickSwitchBack = onQuickSwitchBack,
        onSettings = {},
    )
}

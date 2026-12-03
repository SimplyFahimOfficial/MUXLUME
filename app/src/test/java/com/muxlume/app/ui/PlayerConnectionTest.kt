package com.muxlume.app.ui

import android.content.ComponentName
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import com.muxlume.app.MuxlumeApp
import com.muxlume.app.playback.PlaybackService
import com.muxlume.app.ui.player.PlayerScreen
import com.muxlume.app.ui.theme.MuxlumeTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PlayerConnectionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `a rejected playback service connection offers Retry and Back`() {
        val app = ApplicationProvider.getApplicationContext<MuxlumeApp>()
        shadowOf(app).declareComponentUnbindable(ComponentName(app, PlaybackService::class.java))
        val message = "Couldn’t connect to the playback service."
        var left = false
        compose.setContent { MuxlumeTheme { PlayerScreen { left = true } } }
        compose.waitUntil(15_000) { compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithText("Retry").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick()
        compose.runOnIdle { assertThat(left).isTrue() }
    }
}

package com.muxlume.app.ui

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.muxlume.app.MuxlumeApp
import com.muxlume.app.data.db.ItemEntity
import com.muxlume.app.data.db.ItemKind
import com.muxlume.app.data.db.SourceEntity
import com.muxlume.app.data.db.SourceType
import com.muxlume.app.playback.MediaIds
import com.muxlume.app.ui.player.ServersSheet
import com.muxlume.app.ui.player.rememberServerChoices
import com.muxlume.app.ui.theme.MuxlumeTheme
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ServersSheetTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `the picker opens and offers saved servers even when discovery fails`() {
        val db = ApplicationProvider.getApplicationContext<MuxlumeApp>().container.db
        val primaryId = runBlocking {
            val source = db.sources().insert(SourceEntity(name = "Fixture", type = SourceType.M3U_URL, secret = "", label = "Fixture", allowHttp = false, createdAt = 0))
            val primary = ItemEntity(sourceId = source, kind = ItemKind.LIVE, stableKey = "main", name = "Local News", groupTitle = "News", logo = null, position = 0)
            db.items().insertAll(listOf(primary, primary.copy(stableKey = "alt", name = "Local News HD", position = 1)))
            db.channelServers().add(source, "main", source, "alt")
            db.openHelper.writableDatabase.execSQL("DROP TABLE items_fts")
            MediaIds.of(source, "main")
        }
        compose.setContent {
            MuxlumeTheme {
                var open by remember { mutableStateOf(false) }
                TextButton({ open = true }) { Text("Open servers") }
                if (open) {
                    val choices = rememberServerChoices(primaryId)
                    ServersSheet(primaryId, primaryId, choices, onPlay = {}, onDismiss = { open = false })
                }
            }
        }
        compose.onNodeWithText("Open servers").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithText("Saved servers").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Local News HD", useUnmergedTree = true).assertExists()
    }
}

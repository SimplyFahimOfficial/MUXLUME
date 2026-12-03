package com.muxlume.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.muxlume.app.MuxlumeApp
import com.muxlume.app.data.db.FavoriteEntity
import com.muxlume.app.data.db.ItemEntity
import com.muxlume.app.data.db.ItemKind
import com.muxlume.app.data.db.SourceEntity
import com.muxlume.app.data.db.SourceType
import com.muxlume.app.ui.live.LiveScreen
import com.muxlume.app.ui.theme.MuxlumeTheme
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class LiveCategoriesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val db get() = ApplicationProvider.getApplicationContext<MuxlumeApp>().container.db
    private lateinit var nav: NavHostController
    private var home = 0L

    @Before
    fun seed() = runBlocking {
        home = source("Home lineup", 303)
        val away = source("Away lineup", 1)
        db.items().insertAll(
            List(300) { channel(home, it, "Channel %03d".format(it), "Movies") } +
                listOf(
                    channel(home, 300, "Local News", "General"), channel(home, 301, "Orphan Channel", ""),
                    channel(home, 302, "Local Sports", "General"), channel(away, 0, "Backup News", "General"),
                ),
        )
        db.favorites().add(FavoriteEntity(home, "300", 10))
    }

    private suspend fun source(name: String, count: Int) = db.sources().insert(
        SourceEntity(name = name, type = SourceType.M3U_URL, secret = "", label = name, allowHttp = false, createdAt = 0, refreshedAt = 1, liveCount = count),
    )

    private fun channel(source: Long, position: Int, name: String, group: String) =
        ItemEntity(sourceId = source, kind = ItemKind.LIVE, stableKey = "$position", name = name, groupTitle = group, logo = null, position = position)

    private fun start() {
        compose.setContent {
            MuxlumeTheme(reduceMotion = true) {
                val controller = rememberNavController()
                nav = controller
                NavHost(controller, startDestination = "live") {
                    composable("live") { LiveScreen(Nav(controller)) }
                    composable<PlayerRoute> { Text("Fixture player") }
                }
            }
        }
        waitFor("Home lineup")
    }

    private fun waitFor(text: String) = compose.waitUntil(15_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    private fun row(name: String, state: String) = compose.onNode(hasText(name) and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, state))

    @Test
    fun `categories expand lazily and restore a scrolled channel on returning from the player route`() {
        start()
        waitFor("Movies")
        compose.onNodeWithText("Channel 000").assertDoesNotExist()
        row("Movies", "Collapsed").performClick()
        waitFor("Channel 000")
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).performScrollToIndex(251)
        waitFor("Channel 250")
        compose.runOnIdle { nav.navigate(PlayerRoute) }
        waitFor("Fixture player")
        compose.runOnIdle { nav.popBackStack() }
        waitFor("Channel 250")
        compose.onNodeWithText("Channel 250").assertIsDisplayed()
    }

    @Test
    fun `playlists keep separate categories and All and Favorites remain available`() {
        start()
        waitFor("General")
        row("General", "Collapsed").performClick()
        waitFor("Local News")
        compose.onNodeWithText("Away lineup").performClick()
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("General") and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed")).fetchSemanticsNodes().isNotEmpty() }
        row("General", "Collapsed").performClick()
        waitFor("Backup News")
        row("General", "Expanded").performClick()
        compose.onNodeWithText("Backup News").assertDoesNotExist()

        compose.onNodeWithText("Home lineup").performClick()
        waitFor("Local News")
        waitFor("Local Sports")
        compose.onNodeWithText("Favorites").performClick()
        waitFor("Local News")
        compose.waitUntil(15_000) { compose.onAllNodesWithText("Local Sports").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Channel 000").assertDoesNotExist()
        compose.onNodeWithText("All").performClick()
        waitFor("Channel 000")
        compose.onNodeWithText("Categories").performClick()
        waitFor("Ungrouped")
        row("Ungrouped", "Collapsed").performClick()
        waitFor("Orphan Channel")
        compose.onNodeWithText("Categories").performClick()
        row("Ungrouped", "Collapsed").assertExists()
        compose.onNodeWithText("Orphan Channel").assertDoesNotExist()
    }

    @Test
    fun `refresh clears a removed category expansion and shows the empty playlist state`() {
        start()
        waitFor("General")
        row("General", "Collapsed").performClick()
        waitFor("Local News")

        runBlocking { db.items().commitPending(home) }
        waitFor("Nothing in this list")
        runBlocking { db.items().insertAll(listOf(channel(home, 0, "Returned News", "General"))) }
        waitFor("General")
        row("General", "Collapsed").assertExists()
        compose.onNodeWithText("Returned News").assertDoesNotExist()
    }
}

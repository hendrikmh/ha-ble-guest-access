package dev.bleguestaccess.app

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import java.io.File
import java.time.Duration
import kotlinx.coroutines.MainScope
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w360dp-h740dp-xhdpi")
class MainScreenTest {
    @get:Rule
    val rule = createComposeRule()

    private val link = object : HouseLink {
        override var listener: HouseLink.Listener? = null
        val sent = mutableListOf<ByteArray>()
        override fun open() {}
        override fun close() {}
        override fun drop(central: String) {}
        override fun reset() {}
        override fun stopAdvertising() {}
        override fun send(message: ByteArray, central: String) {
            sent += message
        }
    }
    private val receiver = object : StatusListener {
        override fun start(onPacket: (ByteArray) -> Unit) {}
        override fun stop() {}
    }
    private val store = object : CredentialStore {
        override fun load(): Credentials? = null
        override fun save(credentials: Credentials) {}
        override fun delete() {}
    }

    private fun show(): HouseConnection {
        val house = HouseConnection(
            link, receiver, store, MainScope(), "Test phone", clock = { 0 })
        rule.setContent { GuestAccessTheme { MainScreen(house) } }
        return house
    }

    /** Set the Gradle property "screenshots" to a folder to keep pictures. */
    private fun picture(name: String) {
        val folder = System.getProperty("screenshots") ?: return
        val sdk = android.os.Build.VERSION.SDK_INT
        File(folder, "$name-$sdk.png").outputStream().use {
            rule.onRoot().captureToImage().asAndroidBitmap()
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    /** Also lets the time pass for everything that waits outside the user interface. */
    private fun waitUntil(condition: () -> Boolean) = rule.waitUntil(20_000) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        condition()
    }

    private fun waitFor(text: String) =
        waitUntil { rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    private fun showDemo(): HouseConnection {
        val house = show()
        rule.onNodeWithText("Welcome").assertIsDisplayed()
        picture("welcome")
        rule.onNodeWithText("Try the demo").performClick()
        waitFor("Leave demo")
        return house
    }

    @Test
    fun `controls the demo house`() {
        val house = showDemo()
        rule.onNodeWithText("Demo house").assertIsDisplayed()
        picture("list")
        val list = rule.onNode(hasScrollToNodeAction())
        rule.onNodeWithContentDescription("Raise, Heating").performScrollTo().performClick()
        waitUntil { house.functions.first { it.id == "heating" }.value == 21.5 }
        rule.onNodeWithContentDescription("Heating, 21.5 °C").assertIsDisplayed()

        rule.onNodeWithContentDescription("Brightness, Ceiling light").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it.invoke(29.7f) }
        waitUntil { house.functions.first { it.id == "ceiling" }.value == 30.0 }
        rule.onNodeWithContentDescription("Mirror light").performScrollTo().performClick()
        waitUntil { house.busy.isEmpty() }
        rule.onNodeWithContentDescription("Mirror light").assertIsOn()

        list.performScrollToNode(hasText("Bluetooth signal"))
        rule.onNodeWithText("Good (-64 dBm)").assertIsDisplayed()
        picture("list-end")
        list.performScrollToNode(hasText("Music"))
        rule.onNodeWithContentDescription("Music, Off").performClick()
        rule.onNodeWithText("Jazz").performClick()
        waitUntil { house.functions.first { it.id == "music" }.state == "Jazz" }

        rule.onNodeWithContentDescription("More").performClick()
        rule.onNodeWithText("Reconnect").assertDoesNotExist()
        rule.onNodeWithText("About and privacy").performClick()
        rule.onNodeWithText("Your privacy").assertIsDisplayed()
        picture("about")
        rule.onNodeWithContentDescription("Done").performClick()
        rule.onNodeWithContentDescription("More").performClick()
        rule.onNodeWithText("Leave demo").performClick()
        rule.onNodeWithText("Welcome").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w900dp-h560dp-night-xhdpi")
    fun `shows the demo on a dark tablet`() {
        showDemo()
        rule.onNodeWithText("Ceiling light").assertIsDisplayed()
        picture("tablet")
    }

    @Test
    fun `connects and rests`() {
        val house = show()
        val simulated = SimulatedHouse()
        rule.runOnIdle {
            house.accept(simulated.qrCode)
            link.listener!!.onOpen("proxy")
        }
        rule.onNodeWithContentDescription("Searching for the house").assertIsDisplayed()
        val connection = simulated.connect()
        fun say(json: String) =
            rule.runOnIdle { link.listener!!.onMessage(connection.encrypt(json), "proxy") }
        rule.runOnIdle {
            link.listener!!.onMessage(connection.answer(link.sent.removeAt(0)), "proxy")
            connection.finish(link.sent.removeAt(0))
        }
        rule.mainClock.advanceTimeBy(600)
        picture("connecting")
        say("""{"t":"welcome","client":"Anna","expires":null}""")
        say("""{"t":"functions","functions":[
            {"id":"a","name":"Stairs","kind":"light","actions":["on","off"],"state":"on",
            "available":true}]}""")
        waitFor("Stairs")
        say("""{"t":"signal","rssi":-90}""")
        rule.onNodeWithText("Weak connection. Another spot in the room may work better.")
            .assertIsDisplayed()
        picture("weak")
        say("""{"t":"broadcast","key":"${"A".repeat(43)}=","fields":[]}""")
        say("""{"t":"bye","reason":"idle"}""")
        rule.onNodeWithText("Not connected. The states may be out of date.").assertIsDisplayed()
        rule.onNodeWithText("Stairs").assertIsDisplayed()
        // Only up to Android 11, a scan counts as a use of the location.
        val asksForLocation = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S
        rule.onAllNodes(hasText("Allow")).fetchSemanticsNodes().let {
            assertEquals(asksForLocation, it.isNotEmpty())
        }
        picture("resting")
        rule.onNodeWithText("Reconnect").performClick()
        rule.onNodeWithText("Reconnecting").assertIsDisplayed()
    }

    @Test
    fun `explains Bluetooth problems`() {
        val house = show()
        rule.runOnIdle {
            house.accept(SimulatedHouse().qrCode)
            link.listener!!.onProblem(BluetoothProblem.CannotAdvertise)
        }
        rule.onNodeWithText("Bluetooth is not ready").assertIsDisplayed()
        picture("bluetooth")
        rule.runOnIdle { house.accept("https://example.com") }
        rule.onNodeWithText("OK").performClick()
        rule.onNodeWithText("OK").assertDoesNotExist()
    }
}

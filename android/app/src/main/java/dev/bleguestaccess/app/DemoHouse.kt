package dev.bleguestaccess.app

import java.time.Duration
import java.time.Instant

/**
 * A made-up house for people who want to try the app without an invitation,
 * such as app reviewers. Nothing is sent over Bluetooth.
 */
class DemoHouse {
    val expires: Instant = Instant.now() + Duration.ofDays(3)

    var functions = listOf(
        HouseFunction(
            id = "ceiling", name = "Ceiling light", area = "Guest room", kind = "light",
            actions = listOf("on", "off", "brightness"), state = "on", available = true,
            value = 60.0),
        HouseFunction(
            id = "blind", name = "Blind", area = "Guest room", kind = "cover",
            actions = listOf("open", "close", "stop"), state = "open", available = true),
        HouseFunction(
            id = "heating", name = "Heating", area = "Guest room", kind = "climate",
            actions = listOf("temperature"), state = "heat", available = true, value = 21.0,
            current = 20.5, min = 17.0, max = 24.0, step = 0.5, unit = "°C"),
        HouseFunction(
            id = "good-night", name = "Good night", area = "Guest room", kind = "scene",
            actions = listOf("activate"), state = "", available = true),
        HouseFunction(
            id = "mirror", name = "Mirror light", area = "Guest bath", kind = "switch",
            actions = listOf("on", "off"), state = "off", available = true),
        HouseFunction(
            id = "fan", name = "Fan", area = "Guest bath", kind = "fan",
            actions = listOf("on", "off"), state = "off", available = true),
        HouseFunction(
            id = "humidity", name = "Humidity", area = "Guest bath", kind = "sensor",
            actions = emptyList(), state = "48", available = true, unit = "%"),
        HouseFunction(
            id = "front-door", name = "Front door", area = "Hall", kind = "lock",
            actions = listOf("lock", "unlock"), state = "locked", available = true),
        HouseFunction(
            id = "music", name = "Music", area = "Living room", kind = "select",
            actions = listOf("select"), state = "Off", available = true,
            options = listOf("Off", "Jazz", "Classical", "Radio")),
        HouseFunction(
            id = "terrace", name = "Terrace lights", area = "Terrace", kind = "switch",
            actions = listOf("on", "off"), state = "unavailable", available = false),
    )
        private set

    /** Changes the made-up devices the way real ones would. */
    fun perform(action: String, id: String, value: CommandValue?) {
        when (action) {
            "on", "off" -> update(id) { it.copy(state = action) }
            "brightness" -> if (value is CommandValue.Number) {
                update(id) { it.copy(state = "on", value = value.number) }
            }
            "temperature" -> if (value is CommandValue.Number) {
                update(id) { it.copy(value = value.number) }
            }
            "select" -> if (value is CommandValue.Text) {
                update(id) { it.copy(state = value.text) }
            }
            "open" -> update(id) { it.copy(state = "open") }
            "close" -> update(id) { it.copy(state = "closed") }
            "lock" -> update(id) { it.copy(state = "locked") }
            "unlock" -> update(id) { it.copy(state = "unlocked") }
            "activate" -> {
                // The only scene is "Good night".
                update("ceiling") { it.copy(state = "off") }
                update("mirror") { it.copy(state = "off") }
                update("blind") { it.copy(state = "closed") }
            }
        }
    }

    private fun update(id: String, change: (HouseFunction) -> HouseFunction) {
        functions = functions.map { if (it.id == id) change(it) else it }
    }

    companion object {
        /** The content of the QR code that opens the demo. */
        const val QR_CODE = "BLEGUEST-DEMO"
        const val CLIENT_NAME = "Demo house"
        const val SIGNAL = -64
    }
}

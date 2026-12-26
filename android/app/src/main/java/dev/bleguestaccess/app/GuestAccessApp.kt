package dev.bleguestaccess.app

import android.app.Application
import android.os.Build
import android.os.SystemClock
import java.util.Locale
import kotlinx.coroutines.MainScope

class GuestAccessApp : Application() {
    /** Outlives the activity, which Android replaces when the screen turns. */
    val house by lazy {
        val scope = MainScope()
        HouseConnection(
            link = PeripheralLink(this),
            receiver = StatusReceiver(this, scope),
            store = KeystoreCredentialStore(this),
            scope = scope,
            deviceName = deviceName(Build.MANUFACTURER, Build.MODEL),
            clock = SystemClock::elapsedRealtime)
    }
}

/** For example "Google Pixel 9". Many models already start with the brand. */
fun deviceName(manufacturer: String, model: String): String {
    if (model.startsWith(manufacturer, ignoreCase = true)) return model
    return manufacturer.replaceFirstChar { it.titlecase(Locale.ROOT) } + " " + model
}

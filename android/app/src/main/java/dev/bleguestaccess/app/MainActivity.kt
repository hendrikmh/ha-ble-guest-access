package dev.bleguestaccess.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class MainActivity : ComponentActivity() {
    private val house get() = (application as GuestAccessApp).house

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            GuestAccessTheme { MainScreen(house) }
        }
    }

    override fun onStart() {
        super.onStart()
        house.resume()
    }

    override fun onStop() {
        super.onStop()
        // Turning the screen does not end the connection.
        if (!isChangingConfigurations) house.suspend()
    }
}

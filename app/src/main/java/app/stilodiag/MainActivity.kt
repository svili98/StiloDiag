package app.stilodiag

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.stilodiag.ui.AppScreen
import app.stilodiag.ui.VehicleTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val controller = (application as VehicleApp).controller
        setContent { VehicleTheme { AppScreen(controller) } }
    }
}

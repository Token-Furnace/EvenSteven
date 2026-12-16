package org.evensteven.shell

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import org.evensteven.shell.ui.ShellScreen

/**
 * Standalone shell entry point. Unlike the full app's MainActivity it
 * references no EvenStevenApp, accounts, services or engines, and it
 * requests no runtime permissions or phone roles.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ShellScreen()
        }
    }
}

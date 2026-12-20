package com.watchai.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.watchai.app.ui.WatchAiApp
import com.watchai.app.util.Permissions
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var permissionRevision by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { WatchAiApp(permissionRevision) }
    }

    override fun onResume() {
        super.onResume()
        permissionRevision++
        graph.scope.launch {
            if (graph.settings.current().enabled) {
                if (!Permissions.hasFullPhotoAccess(this@MainActivity)) graph.mode.setEnabled(false)
                else graph.observer.scan()
            }
        }
    }
}

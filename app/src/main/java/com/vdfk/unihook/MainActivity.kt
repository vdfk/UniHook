package com.vdfk.unihook

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vdfk.unihook.ui.UniHookApp
import com.vdfk.unihook.ui.state.UniHookViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as UniHookApplication
        val factory = UniHookViewModel.factory(app.repository, app.rootActions)
        setContent {
            val viewModel: UniHookViewModel = viewModel(factory = factory)
            UniHookApp(viewModel)
        }
    }

    override fun onResume() {
        super.onResume()
        (application as UniHookApplication).repository.refresh()
    }
}

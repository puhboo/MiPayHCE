package com.puhboo.mipayhce.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.puhboo.mipayhce.ui.screens.MainScreen
import com.puhboo.mipayhce.ui.theme.MiPayHceTheme
import com.puhboo.mipayhce.ui.viewmodel.MainViewModel

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MiPayHceTheme {
                MainScreen(viewModel = viewModel)
            }
        }
    }
}

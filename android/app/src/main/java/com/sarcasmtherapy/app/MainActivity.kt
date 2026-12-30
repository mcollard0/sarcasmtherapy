package com.sarcasmtherapy.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.sarcasmtherapy.app.ui.SarcasmTherapyTheme
import com.sarcasmtherapy.app.ui.TherapyChatScreen
import com.sarcasmtherapy.app.ui.TherapyViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SarcasmTherapyTheme {
                val therapyViewModel: TherapyViewModel = viewModel()
                TherapyChatScreen(viewModel = therapyViewModel)
            }
        }
    }
}

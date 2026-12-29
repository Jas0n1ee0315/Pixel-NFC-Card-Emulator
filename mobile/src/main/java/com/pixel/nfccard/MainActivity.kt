package com.pixel.nfccard

import android.nfc.NfcAdapter
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.pixel.nfccard.ui.MainScreen
import com.pixel.nfccard.ui.MainViewModel
import com.pixel.nfccard.ui.theme.PixelNfcExpressiveTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private var nfcAdapter: NfcAdapter? = null
    private var readerRequested = false

    private val readerCallback = NfcAdapter.ReaderCallback { tag ->
        val id = tag.id ?: return@ReaderCallback
        if (id.isNotEmpty()) {
            vibrateFeedback()
            runOnUiThread {
                viewModel.onNfcTagScanned(id)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)

        setContent {
            PixelNfcExpressiveTheme {
                MainScreen(
                    viewModel = viewModel,
                    onReaderModeActiveChange = { active ->
                        readerRequested = active
                        updateReaderMode()
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateReaderMode()
    }

    override fun onPause() {
        super.onPause()
        nfcAdapter?.disableReaderMode(this)
    }

    private fun updateReaderMode() {
        val adapter = nfcAdapter ?: return
        if (readerRequested) {
            val flags = NfcAdapter.FLAG_READER_NFC_A or
                NfcAdapter.FLAG_READER_NFC_B or
                NfcAdapter.FLAG_READER_NFC_F or
                NfcAdapter.FLAG_READER_NFC_V or
                NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
            adapter.enableReaderMode(this, readerCallback, flags, null)
        } else {
            adapter.disableReaderMode(this)
        }
    }

    private fun vibrateFeedback() {
        runCatching {
            val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            val vibrator: Vibrator? = vm?.defaultVibrator
            vibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        }
    }
}

package slopsoft.slopify

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.tooling.preview.Preview
import java.io.ByteArrayOutputStream

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val picker: CoverPicker = { receive ->
                val launcher =
                    rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                        if (uri != null) {
                            receive {
                                checkNotNull(contentResolver.openInputStream(uri)).use { input ->
                                    val output = ByteArrayOutputStream()
                                    val buffer = ByteArray(8192)
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        require(output.size() + count <= COVER_LIMIT)
                                        output.write(buffer, 0, count)
                                    }
                                    output.toByteArray()
                                }
                            }
                        }
                    }
                val choose: () -> Unit = { launcher.launch("image/*") }
                choose
            }
            CompositionLocalProvider(LocalCoverPicker provides picker) {
                App(onAccentChanged = ::updateLauncherIcon, backHandler = { enabled, onBack -> BackHandler(enabled, onBack) })
            }
        }
    }
}

@Preview
@Composable
fun AppAndroidPreview() {
    App()
}

package app.contained

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.content.IntentCompat

class MainActivity : ComponentActivity() {
    private val model: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { ContainedUi(model) }
        if (savedInstanceState == null) receive(intent)
    }

    override fun onResume() {
        super.onResume()
        model.learnWaitingTopics()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) {
        val files = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return
        }.filter { it.scheme == "content" && it.authority?.startsWith(packageName) != true }
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        if (files.isNotEmpty()) model.addFiles(files)
        else if (!text.isNullOrBlank()) model.addShared(intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty(), text)
    }
}

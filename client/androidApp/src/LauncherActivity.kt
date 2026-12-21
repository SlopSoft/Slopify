package slopsoft.slopify

import android.app.Activity
import android.content.Intent
import android.os.Bundle

class LauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val color = componentName.className.removePrefix("$packageName.Launcher")
        val main = Intent.makeMainActivity(playerComponent(color))
        startActivity(main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}

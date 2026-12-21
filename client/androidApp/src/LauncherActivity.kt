package slopsoft.slopify

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle

class LauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val main = Intent.makeMainActivity(ComponentName(this, MainActivity::class.java))
        startActivity(main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}

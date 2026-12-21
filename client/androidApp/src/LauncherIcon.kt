package slopsoft.slopify

import android.app.Activity
import android.app.ActivityManager.TaskDescription
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.util.Log

private val icons =
    mapOf(
        "Orange" to R.color.icon_orange,
        "Red" to R.color.icon_red,
        "Pink" to R.color.icon_pink,
        "Magenta" to R.color.icon_magenta,
        "Purple" to R.color.icon_purple,
        "Blue" to R.color.icon_blue,
        "Sky" to R.color.icon_sky,
        "Cyan" to R.color.icon_cyan,
        "Green" to R.color.icon_green,
        "Lime" to R.color.icon_lime,
        "Yellow" to R.color.icon_yellow,
        "White" to R.color.icon_white,
        "Gray" to R.color.icon_gray,
        "Black" to R.color.icon_black,
    )

private fun distance(
    a: Int,
    b: Int,
): Int {
    val r = (a shr 16 and 255) - (b shr 16 and 255)
    val g = (a shr 8 and 255) - (b shr 8 and 255)
    val blue = (a and 255) - (b and 255)
    return r * r + g * g + blue * blue
}

internal fun Context.playerComponent(color: String) = ComponentName(this, "$packageName.Player$color")

@Suppress("DEPRECATION")
private fun Activity.updateTaskIcon(color: String) {
    val icon = packageManager.getActivityInfo(playerComponent(color), 0).iconResource
    val label = getString(R.string.app_name)
    val description =
        when {
            Build.VERSION.SDK_INT >= 33 -> {
                TaskDescription
                    .Builder()
                    .setLabel(label)
                    .setIcon(icon)
                    .build()
            }

            Build.VERSION.SDK_INT >= 28 -> {
                TaskDescription(label, icon)
            }

            else -> {
                val drawable = getDrawable(icon) ?: return
                val bitmap = Bitmap.createBitmap(drawable.intrinsicWidth, drawable.intrinsicHeight, Bitmap.Config.ARGB_8888)
                drawable.setBounds(0, 0, bitmap.width, bitmap.height)
                drawable.draw(Canvas(bitmap))
                TaskDescription(label, bitmap)
            }
        }
    setTaskDescription(description)
}

internal fun Activity.updateLauncherIcon(accent: Int) {
    val selected = icons.minBy { distance(accent, getColor(it.value)) }.key
    updateTaskIcon(selected)
    val pm = packageManager
    val changes = mutableMapOf<ComponentName, Int>()
    for (name in icons.keys) {
        val component = ComponentName(this, "$packageName.Launcher$name")
        val enabled =
            when (pm.getComponentEnabledSetting(component)) {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> name == "Orange"
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                else -> false
            }
        if (enabled != (name == selected)) {
            changes[component] =
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_DISABLED else PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
    }
    if (changes.isEmpty()) return
    try {
        if (Build.VERSION.SDK_INT >= 33) {
            pm.setComponentEnabledSettings(
                changes.map { (component, state) ->
                    PackageManager.ComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
                },
            )
        } else {
            // Keep at least one launcher entry available throughout the switch.
            for ((component, state) in changes.entries.sortedByDescending { it.value == PackageManager.COMPONENT_ENABLED_STATE_ENABLED }) {
                pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            }
        }
    } catch (failure: SecurityException) {
        Log.w("Slopify", "Launcher icon change denied", failure)
    } catch (failure: IllegalArgumentException) {
        Log.w("Slopify", "Launcher icon unavailable", failure)
    }
}

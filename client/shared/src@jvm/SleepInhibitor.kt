package slopsoft.slopify

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNot

internal suspend fun inhibitSleepDuringPlayback(
    status: Flow<PlaybackStatus>,
    acquire: () -> AutoCloseable?,
) {
    // Loading covers both initial preloading and buffering during playback.
    status
        .filterNot { it == PlaybackStatus.Loading }
        .distinctUntilChanged()
        .collectLatest { state ->
            if (state == PlaybackStatus.Playing) {
                acquire()?.use { awaitCancellation() }
            }
        }
}

@Suppress("ktlint:standard:function-naming") // JNA uses the exported C names.
private interface Gio : Library {
    fun g_dbus_connection_new_for_address_sync(
        address: String,
        flags: Int,
        observer: Pointer?,
        cancellable: Pointer?,
        error: Pointer?,
    ): Pointer?

    fun g_variant_new_parsed(format: String): Pointer

    fun g_dbus_connection_call_sync(
        connection: Pointer,
        destination: String,
        path: String,
        iface: String,
        method: String,
        parameters: Pointer,
        replyType: Pointer?,
        flags: Int,
        timeoutMillis: Int,
        cancellable: Pointer?,
        error: Pointer?,
    ): Pointer?

    fun g_variant_unref(value: Pointer)

    fun g_dbus_connection_close_sync(
        connection: Pointer,
        cancellable: Pointer?,
        error: Pointer?,
    ): Int

    fun g_object_unref(value: Pointer)
}

private val gio by lazy { Native.load("libgio-2.0.so.0", Gio::class.java) }

internal fun acquireSleepInhibitor(): AutoCloseable? {
    val address = System.getenv("DBUS_SESSION_BUS_ADDRESS") ?: return null
    return try {
        gio.inhibitSuspend(address)
    } catch (_: LinkageError) {
        null
    }
}

private fun Gio.inhibitSuspend(address: String): AutoCloseable? {
    // A private connection ties the portal request to this playback session.
    // Disconnecting releases it even if the portal hasn't answered yet.
    val authenticationClient = 1
    val messageBusConnection = 8
    val bus =
        g_dbus_connection_new_for_address_sync(address, authenticationClient or messageBusConnection, null, null, null)
            ?: return null
    val lease =
        AutoCloseable {
            g_dbus_connection_close_sync(bus, null, null)
            g_object_unref(bus)
        }
    var acquired = false
    try {
        // Request both suspend (4) and idle (8) so the desktop also keeps the display awake.
        // call_sync consumes the floating parameters variant.
        val reply =
            g_dbus_connection_call_sync(
                bus,
                "org.freedesktop.portal.Desktop",
                "/org/freedesktop/portal/desktop",
                "org.freedesktop.portal.Inhibit",
                "Inhibit",
                g_variant_new_parsed("('', uint32 12, {'reason': <'Slopify playback'>})"),
                null,
                0,
                2000,
                null,
                null,
            ) ?: return null
        g_variant_unref(reply)
        acquired = true
        return lease
    } finally {
        if (!acquired) lease.close()
    }
}

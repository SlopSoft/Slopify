package slopsoft.slopify

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.util.UUID

@Suppress("ktlint:standard:function-naming") // JNA matches these names to the exported C symbols.
private interface LibSecret : Library {
    fun secret_schema_new(
        name: String,
        flags: Int,
        vararg attributes: Any,
    ): Pointer?

    fun secret_schema_unref(schema: Pointer)

    fun secret_password_store_sync(
        schema: Pointer,
        collection: String?,
        label: String,
        password: String,
        cancellable: Pointer?,
        error: Pointer?,
        vararg attributes: String,
    ): Int

    fun secret_password_lookup_sync(
        schema: Pointer,
        cancellable: Pointer?,
        error: Pointer?,
        vararg attributes: String,
    ): Pointer?

    fun secret_password_clear_sync(
        schema: Pointer,
        cancellable: Pointer?,
        error: Pointer?,
        vararg attributes: String,
    ): Int

    fun secret_password_free(password: Pointer)
}

internal object DesktopSessionVault : SessionVault {
    private val library by lazy {
        Native.load("libsecret-1.so.0", LibSecret::class.java, mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"))
    }

    private fun <T> withSchema(block: LibSecret.(Pointer) -> T): T {
        try {
            // JNA terminates C varargs with NULL. Both SECRET_SCHEMA_NONE and ATTRIBUTE_STRING are zero.
            val schema = checkNotNull(library.secret_schema_new("slopsoft.slopify.Session", 0, "id", 0))
            try {
                return library.block(schema)
            } finally {
                library.secret_schema_unref(schema)
            }
        } catch (failure: LinkageError) {
            throw IllegalStateException("Secret Service unavailable", failure)
        }
    }

    override fun store(value: String): String =
        withSchema { schema ->
            val id = UUID.randomUUID().toString()
            check(secret_password_store_sync(schema, null, "Slopify", value, null, null, "id", id) != 0)
            id
        }

    override fun read(reference: String): String =
        withSchema { schema ->
            val id = UUID.fromString(reference).toString()
            val password = checkNotNull(secret_password_lookup_sync(schema, null, null, "id", id))
            try {
                password.getString(0, "UTF-8")
            } finally {
                secret_password_free(password)
            }
        }

    override fun remove(reference: String) {
        withSchema { schema ->
            val id = UUID.fromString(reference).toString()
            check(secret_password_clear_sync(schema, null, null, "id", id) != 0)
        }
    }
}

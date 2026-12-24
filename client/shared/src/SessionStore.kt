package slopsoft.slopify

import io.ktor.http.Url
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal class Connection(
    val address: String,
    val secret: String? = null,
) {
    val endpoint = setupEndpoint(address)

    fun decode(value: String): AccountSession {
        val fields = Json.parseToJsonElement(value).jsonObject
        // Never send a credential to an address substituted in local settings.
        check(fields.getValue("endpoint").jsonPrimitive.content == endpoint.toString())
        return AccountSession(
            fields.getValue("token").jsonPrimitive.content,
            fields.getValue("admin").jsonPrimitive.boolean,
            fields["username"]?.jsonPrimitive?.content,
        )
    }
}

internal fun AccountSession.encode(endpoint: Url): String =
    buildJsonObject {
        put("endpoint", endpoint.toString())
        put("token", token)
        put("admin", isAdmin)
        username?.let { put("username", it) }
    }.toString()

internal interface SessionVault {
    fun store(value: String): String

    fun read(reference: String): String

    fun remove(reference: String)
}

internal class SessionStore(
    private val file: AppFile,
    private val vault: SessionVault,
) {
    private fun readConnection(): Connection? {
        if (!file.exists) return null
        val fields = Json.parseToJsonElement(file.readText()).jsonObject
        return Connection(fields.getValue("address").jsonPrimitive.content, fields["secret"]?.jsonPrimitive?.content)
    }

    suspend fun load(): Connection? = withContext(Dispatchers.IO) { readConnection() }

    suspend fun unlock(connection: Connection): AccountSession =
        withContext(Dispatchers.IO) {
            connection.decode(vault.read(checkNotNull(connection.secret)))
        }

    suspend fun save(
        address: String,
        session: AccountSession? = null,
    ) {
        withContext(Dispatchers.IO) {
            val previous = runCatching { readConnection()?.secret }.getOrNull()
            val secret = session?.let { vault.store(it.encode(setupEndpoint(address))) }
            try {
                val fields =
                    buildJsonObject {
                        put("address", address)
                        if (secret != null) put("secret", secret)
                    }
                file.writeText(fields.toString())
            } catch (failure: Exception) {
                if (secret != null) vault.remove(secret)
                throw failure
            }
            if (previous != null && previous != secret) vault.remove(previous)
        }
    }
}

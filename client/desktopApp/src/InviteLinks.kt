package slopsoft.slopify

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import java.io.Closeable
import java.io.IOException
import java.net.ConnectException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import kotlin.concurrent.thread

internal class InviteLinks(
    private val root: Path = Path.of(System.getenv("XDG_RUNTIME_DIR") ?: System.getProperty("user.home")),
) : Closeable {
    private val channel = Channel<String>(Channel.CONFLATED)
    val invitations = channel.receiveAsFlow()
    private var listener: ServerSocketChannel? = null
    private val dir = root.resolve(".slopify")
    private val socket = dir.resolve("invite.sock")

    // Serialize startup so only one process can replace a stale socket.
    fun start(link: String?): Boolean {
        if (link != null) channel.trySend(link)
        if (!System.getProperty("os.name").startsWith("Linux")) return true
        val privateMode = PosixFilePermissions.fromString("rwx------")
        Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(privateMode))
        if (Files.isSymbolicLink(dir) || Files.getPosixFilePermissions(dir) != privateMode) return true
        val address = UnixDomainSocketAddress.of(socket)
        FileChannel.open(dir.resolve("invite.lock"), CREATE, WRITE).use { lock ->
            lock.lock().use {
                if (Files.exists(socket) && forward(address, link)) return false
                val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                try {
                    server.bind(address)
                } catch (failure: IOException) {
                    server.close()
                    throw failure
                }
                listener = server
                thread(isDaemon = true, name = "Slopify invitations") { listen(server) }
            }
        }
        return true
    }

    private fun forward(
        address: UnixDomainSocketAddress,
        link: String?,
    ): Boolean =
        try {
            SocketChannel.open(address).use { client ->
                if (link != null) Channels.newOutputStream(client).write(link.encodeToByteArray())
            }
            true
        } catch (_: ConnectException) {
            Files.deleteIfExists(socket)
            false
        }

    private fun listen(server: ServerSocketChannel) {
        while (server.isOpen) {
            try {
                server.accept().use { client ->
                    val bytes = Channels.newInputStream(client).readNBytes(4097)
                    if (bytes.size <= 4096) channel.trySend(bytes.decodeToString())
                }
            } catch (_: IOException) {
                if (!server.isOpen) return
            }
        }
    }

    override fun close() {
        listener?.let {
            Files.deleteIfExists(socket)
            it.close()
        }
        channel.close()
    }
}

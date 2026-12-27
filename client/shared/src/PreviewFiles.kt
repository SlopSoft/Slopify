package slopsoft.slopify

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.random.Random

internal class PreviewFiles(
    private val audioDir: AppFile,
) {
    fun create(): AppFile = audioDir.resolve("preview-${Random.nextLong().toString(16)}.mp3")

    suspend fun load(
        file: AppFile,
        download: suspend ((ByteArray, Int) -> Unit) -> Unit,
    ): TrackAudio.Local =
        try {
            withContext(Dispatchers.IO) {
                file.write(download)
                TrackAudio.Local(file.absolutePath)
            }
        } catch (failure: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { file.delete() }
            throw failure
        }
}

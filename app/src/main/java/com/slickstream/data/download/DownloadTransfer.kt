package com.slickstream.data.download

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException

/** The source itself is no good (fake, dead link, error page): drop its bytes and try another. */
internal class SourceRejectedException(message: String) : IOException(message)

/** The device is full. Another source would end the same way, so failover stops here. */
internal class NotEnoughSpaceException(message: String) : IOException(message)

/** The attempt failed because there is no network. Keep the source and its bytes, and try again later. */
internal class WaitingForNetworkException(cause: Throwable) : IOException("no network", cause)

/** True when [error] is the filesystem saying it is full. */
internal fun isOutOfSpace(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(8).any { e ->
        val message = e.message ?: return@any false
        message.contains("ENOSPC") || message.contains("No space left", ignoreCase = true)
    }

/**
 * Bytes missing to fetch [toFetch] into the cache and then copy [toCopy] into the downloads dir, or 0
 * when it fits. On one shared volume both must fit at once, because the copy is made before the cached
 * payload can go.
 */
internal fun storageShortfall(
    toFetch: Long,
    toCopy: Long,
    cacheUsable: Long,
    downloadsUsable: Long,
    sameVolume: Boolean,
    margin: Long,
): Long = if (sameVolume) {
    (toFetch + toCopy + margin - downloadsUsable).coerceAtLeast(0L)
} else {
    (toFetch + margin - cacheUsable).coerceAtLeast(0L) + (toCopy + margin - downloadsUsable).coerceAtLeast(0L)
}

/** File.copyTo that stops when the coroutine is cancelled. The caller removes a partial [dest]. */
internal suspend fun copyCancellable(src: File, dest: File) {
    src.inputStream().use { input ->
        dest.outputStream().use { output ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                output.write(buffer, 0, n)
            }
        }
    }
}

private const val COPY_BUFFER_BYTES = 512 * 1024

private val DOWNLOAD_FILE_NAME = Regex("""^-?\d+_[A-Z]+_-?\d+_-?\d+\..+$""")

/** The download key a file in the downloads dir belongs to. Keys never contain a dot. */
internal fun downloadKeyOf(file: File): String = file.name.substringBefore('.')

/** Files of ours that no download row owns. Anything not named like a download is left alone. */
internal fun orphanedDownloadFiles(files: List<File>, keys: Set<String>, keepPaths: Set<String>): List<File> =
    files.filter {
        DOWNLOAD_FILE_NAME.matches(it.name) && downloadKeyOf(it) !in keys && it.absolutePath !in keepPaths
    }

/** What a partly downloaded direct file is part of, stored beside it so a later run can continue it. */
internal data class PartialInfo(val url: String, val total: Long, val validator: String?) {
    fun encode(): String = listOf(url, total.toString(), validator.orEmpty()).joinToString("\n")

    companion object {
        fun decode(text: String): PartialInfo? {
            val lines = text.split('\n')
            if (lines.size < 3 || lines[0].isBlank()) return null
            return PartialInfo(lines[0], lines[1].toLongOrNull() ?: return null, lines[2].ifBlank { null })
        }
    }
}

/** If-Range needs a strong validator, so weak ETags are skipped in favour of the modification date. */
internal fun rangeValidator(etag: String?, lastModified: String?): String? =
    etag?.trim()?.takeIf { it.startsWith("\"") } ?: lastModified?.trim()?.takeIf { it.isNotEmpty() }

/** What to do with the response to a (possibly ranged) request. Totals are 0 when unknown. */
internal sealed interface TransferPlan {
    data class Append(val total: Long) : TransferPlan
    data class WriteFromStart(val total: Long) : TransferPlan
    object AlreadyComplete : TransferPlan
    /** The bytes on disk don't belong to what the server has now: drop them and ask again. */
    object StartOver : TransferPlan
    data class Retry(val reason: String) : TransferPlan
    data class Reject(val reason: String) : TransferPlan
}

private val CONTENT_RANGE = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
private val UNSATISFIED_RANGE = Regex("""bytes\s+\*/(\d+)""", RegexOption.IGNORE_CASE)

/** [have] is how many bytes are on disk (and were asked to be skipped), [knownTotal] the size seen earlier. */
internal fun planTransfer(
    code: Int,
    have: Long,
    knownTotal: Long,
    contentRange: String?,
    contentLength: Long,
): TransferPlan = when {
    code == 206 -> {
        val match = contentRange?.let { CONTENT_RANGE.find(it) }
        val start = match?.groupValues?.get(1)?.toLongOrNull()
        val total = match?.groupValues?.get(3)?.toLongOrNull()
            ?: if (contentLength > 0) have + contentLength else 0L
        when {
            start != have -> if (have > 0) TransferPlan.StartOver else TransferPlan.Reject("bad partial response")
            have == 0L -> TransferPlan.WriteFromStart(total)
            knownTotal > 0 && total > 0 && total != knownTotal -> TransferPlan.StartOver
            else -> TransferPlan.Append(total)
        }
    }
    code in 200..299 -> TransferPlan.WriteFromStart(contentLength.coerceAtLeast(0L))
    code == 416 && have > 0 -> {
        val total = contentRange?.let { UNSATISFIED_RANGE.find(it) }?.groupValues?.get(1)?.toLongOrNull()
        if (total == have) TransferPlan.AlreadyComplete else TransferPlan.StartOver
    }
    code == 408 || code == 429 || code >= 500 -> TransferPlan.Retry("HTTP $code")
    else -> TransferPlan.Reject("HTTP $code")
}

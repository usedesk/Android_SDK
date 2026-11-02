
package ru.usedesk.chat_sdk.data.repository.api.loader.file

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.core.net.toFile
import ru.usedesk.common_sdk.api.UsedeskApiRepository.Companion.valueOrNull
import ru.usedesk.common_sdk.utils.UsedeskFileUtil.getFileName
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

private const val CHAT_CACHE_PATH = "usedesk/chat"

internal class FileLoaderImpl @Inject constructor(
    appContext: Context
) : FileLoader {

    private val contentResolver = appContext.contentResolver
    private val appCacheDir = appContext.cacheDir

    override suspend fun save(uri: Uri): Uri? = when (ownedCacheFile(uri)) {
        null -> valueOrNull {
            contentResolver.openInputStream(uri)?.use { inputStream ->
                val directory = requireNotNull(cacheDirectory())
                check(directory.mkdirs() || directory.isDirectory)
                val fileName = contentResolver.getFileName(uri)
                val name = "${System.currentTimeMillis()}_${fileCounter.incrementAndGet()}"
                val newFileName = fileName.replaceBeforeLast(
                    '.',
                    name,
                    missingDelimiterValue = name
                )
                val outputFile = File(directory, newFileName)
                try {
                    FileOutputStream(outputFile).use(inputStream::copyTo)
                } catch (e: Throwable) {
                    outputFile.delete()
                    throw e
                }
                Uri.fromFile(outputFile)
            }
        }
        else -> uri
    }

    override suspend fun remove(cachedUri: Uri) {
        try {
            ownedCacheFile(cachedUri)?.delete()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun cacheDirectory(): File? {
        val directory = File(appCacheDir.canonicalFile, CHAT_CACHE_PATH)
        return directory.takeIf { it.canonicalFile == it }
    }

    private fun ownedCacheFile(uri: Uri): File? = valueOrNull {
        when (uri.scheme) {
            ContentResolver.SCHEME_FILE -> uri.toFile().canonicalFile.takeIf {
                it.parentFile == cacheDirectory() && it.isFile
            }
            else -> null
        }
    }

    companion object {
        private val fileCounter = AtomicLong()
    }
}

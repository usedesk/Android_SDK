
package ru.usedesk.chat_sdk.data.repository.api.loader.file

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import ru.usedesk.common_sdk.UsedeskLog
import androidx.core.net.toFile
import ru.usedesk.common_sdk.api.UsedeskApiRepository.Companion.valueOrNull
import ru.usedesk.common_sdk.utils.UsedeskFileUtil.getFileName
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject

private const val CHAT_CACHE_PATH = "usedesk/chat"

internal class FileLoaderImpl @Inject constructor(
    appContext: Context
) : FileLoader {

    private val contentResolver = appContext.contentResolver
    private val appCacheDir = appContext.cacheDir

    override fun isStoredCopy(uri: Uri): Boolean = valueOrNull {
        if (uri.scheme != ContentResolver.SCHEME_FILE) return@valueOrNull false
        val file = uri.toFile().canonicalFile
        file.isFile && file.canRead() &&
                (file.parentFile == appCacheDir.canonicalFile || file.parentFile == cacheDirectory())
    } == true

    override suspend fun save(uri: Uri): Uri? {
        if (ownedCacheFile(uri) != null) return uri
        var stage = "open source"
        var partial: File? = null
        try {
            val input = contentResolver.openInputStream(uri) ?: throw IOException("Provider unavailable")
            input.use {
                stage = "create cache file"
                val directory = requireNotNull(cacheDirectory())
                check(directory.mkdirs() || directory.isDirectory)
                val extension = contentResolver.getFileName(uri).substringAfterLast('.', "")
                val suffix = if (extension.isEmpty() || '/' in extension) "" else ".$extension"
                val output = File.createTempFile("attachment-", suffix, directory)
                partial = output
                stage = "copy bytes"
                FileOutputStream(output).use(it::copyTo)
                check(output.isFile)
            }
            return Uri.fromFile(requireNotNull(partial)).also { partial = null }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            UsedeskLog.onLog("FileLoader") { "$stage failed (${uri.scheme}, ${e.javaClass.simpleName})" }
            return null
        } finally {
            partial?.delete()
        }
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

}

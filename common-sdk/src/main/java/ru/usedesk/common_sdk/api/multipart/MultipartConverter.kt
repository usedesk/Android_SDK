package ru.usedesk.common_sdk.api.multipart

import android.content.ContentResolver
import android.net.Uri
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import ru.usedesk.common_sdk.api.multipart.UsedeskMultipartConverter.FileBytes
import ru.usedesk.common_sdk.api.multipart.UsedeskMultipartConverter.UploadFile
import ru.usedesk.common_sdk.utils.UsedeskFileUtil.getFileName
import ru.usedesk.common_sdk.utils.UsedeskFileUtil.getMimeType
import javax.inject.Inject
import java.io.File
import java.io.FileInputStream

internal class MultipartConverter @Inject constructor(
    private val contentResolver: ContentResolver
) : UsedeskMultipartConverter {
    override fun convert(
        pair: Pair<String, Any?>,
        progressFlow: MutableStateFlow<Pair<Long, Long>>?
    ) = when (val value = pair.second) {
        is String -> MultipartBody.Part.createFormData(pair.first, value)
        is Long -> MultipartBody.Part.createFormData(pair.first, value.toString())
        is Uri -> filePart(pair.first, value, "", "", progressFlow)
        is UploadFile -> filePart(pair.first, value.uri, value.name, value.mimeType, progressFlow)
        is FileBytes -> {
            val uri = value.originalFile.toUri()
            val mimeType = contentResolver.getMimeType(uri)
            val mediaType = mimeType.toMediaTypeOrNull()
            val name = contentResolver.getFileName(uri)
            val requestBody = value.byteArray.toRequestBody(mediaType)
            MultipartBody.Part.createFormData(pair.first, name, requestBody)
        }
        else -> null
    }

    private fun filePart(
        field: String,
        uri: Uri,
        name: String,
        mimeType: String,
        progressFlow: MutableStateFlow<Pair<Long, Long>>?
    ): MultipartBody.Part {
        val type = mimeType.toMediaTypeOrNull() ?: contentResolver.getMimeType(uri).toMediaTypeOrNull()
        val body = ProgressRequestBody(uri.toFile(), type, progressFlow)
        return MultipartBody.Part.createFormData(field, name.ifBlank { contentResolver.getFileName(uri) }, body)
    }
}

private class ProgressRequestBody(
    private val file: File,
    private val mediaType: MediaType?,
    private val progressFlow: MutableStateFlow<Pair<Long, Long>>?
) : RequestBody() {
    override fun contentType() = mediaType

    override fun contentLength() = file.length()

    override fun writeTo(sink: BufferedSink) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        val total = file.length()
        var read: Int
        var uploaded = 0L
        FileInputStream(file).use { inputStream ->
            progressFlow?.value = 0L to total
            while (inputStream.read(buffer).also { read = it } != -1) {
                uploaded += read
                sink.write(buffer, 0, read)
                progressFlow?.value = uploaded to total
            }
        }
    }

    companion object {
        private const val DEFAULT_BUFFER_SIZE = 2048
    }
}
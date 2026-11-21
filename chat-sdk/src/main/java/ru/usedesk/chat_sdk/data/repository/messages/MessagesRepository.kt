
package ru.usedesk.chat_sdk.data.repository.messages

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.core.content.edit
import androidx.core.net.toUri
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.usedesk.chat_sdk.data.repository.api.loader.MessageResponseConverter
import ru.usedesk.chat_sdk.entity.UsedeskChatConfiguration
import ru.usedesk.chat_sdk.entity.UsedeskFile
import ru.usedesk.chat_sdk.entity.UsedeskFileInfo
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientAudio
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientFile
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientImage
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientText
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientVideo
import ru.usedesk.chat_sdk.entity.UsedeskMessageDraft
import ru.usedesk.chat_sdk.entity.UsedeskMessageOwner
import ru.usedesk.common_sdk.api.UsedeskApiRepository.Companion.valueOrNull
import java.nio.charset.StandardCharsets
import java.util.Calendar

internal class MessagesRepository(
    private val appContext: Context,
    private val gson: Gson,
    private val configuration: UsedeskChatConfiguration,
    private val messageResponseConverter: MessageResponseConverter
) : UsedeskMessagesRepository {

    private var inited = false

    private val notSentMessages = hashMapOf<String, NotSentMessage>()
    private var messageDraft = UsedeskMessageDraft()
    private var mutex = Mutex()
    private val encodedUserKey by lazy {
        val bytes = configuration.clientId.toByteArray(StandardCharsets.UTF_8)
        Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE)
    }

    private val sharedPreferences by lazy {
        appContext.getSharedPreferences(
            PREF_NAME + encodedUserKey,
            Context.MODE_PRIVATE
        )
    }

    override suspend fun addNotSentMessage(clientMessage: UsedeskMessageOwner.Client) {
        mutex.withLock {
            sharedPreferences.initIfNeeded()

            if (configuration.cacheMessagesWithFile || clientMessage is UsedeskMessageClientText) {
                val message = toMessage(clientMessage)

                notSentMessages[message.localId] = message

                sharedPreferences.edit {
                    putString(NOT_SENT_MESSAGES_KEY, gson.toJson(notSentMessages.values))
                }
            }
        }
    }

    suspend fun enqueueDraft(messages: List<UsedeskMessageOwner.Client>) = mutex.withLock {
        sharedPreferences.initIfNeeded()
        if (messages.isEmpty() && messageDraft == UsedeskMessageDraft()) return@withLock
        for (message in messages) {
            if (configuration.cacheMessagesWithFile || message is UsedeskMessageClientText) {
                notSentMessages[message.localId] = toMessage(message)
            }
        }
        messageDraft = UsedeskMessageDraft()
        sharedPreferences.edit {
            putString(NOT_SENT_MESSAGES_KEY, gson.toJson(notSentMessages.values))
            remove(DRAFT_TEXT_KEY)
            remove(DRAFT_FILES_KEY)
            remove(DRAFT_ATTACHMENTS_KEY)
        }
    }

    override suspend fun removeNotSentMessage(localId: String) {
        mutex.withLock {
            sharedPreferences.run {
                initIfNeeded()

                notSentMessages.remove(localId)

                edit {
                    putString(NOT_SENT_MESSAGES_KEY, gson.toJson(notSentMessages.values))
                }
            }
        }
    }

    override suspend fun getNotSentMessages() = mutex.withLock {
        sharedPreferences.initIfNeeded()
        notSentMessages.values.map(this@MessagesRepository::toClientMessage)
    }

    override suspend fun setDraft(messageDraft: UsedeskMessageDraft) {
        mutex.withLock {
            sharedPreferences.run {
                initIfNeeded()

                val oldMessageDraft = this@MessagesRepository.messageDraft
                this@MessagesRepository.messageDraft = messageDraft

                edit {
                    if (oldMessageDraft.text != messageDraft.text) {
                        putString(DRAFT_TEXT_KEY, messageDraft.text)
                    }
                    if (!configuration.cacheMessagesWithFile) {
                        remove(DRAFT_FILES_KEY)
                        remove(DRAFT_ATTACHMENTS_KEY)
                    } else if (oldMessageDraft.files != messageDraft.files) {
                        val attachments = messageDraft.files.map {
                            DraftAttachment(it.uri.toString(), it.type, it.name)
                        }
                        putString(DRAFT_ATTACHMENTS_KEY, gson.toJson(attachments))
                        remove(DRAFT_FILES_KEY)
                    }
                }
            }
        }
    }

    override suspend fun getDraft() = mutex.withLock {
        sharedPreferences.initIfNeeded()
        messageDraft
    }

    override suspend fun getNextLocalId() = mutex.withLock {
        var lastLocalId = -10000L
        sharedPreferences.run {
            edit {
                lastLocalId = getLong(LOCAL_ID_KEY, lastLocalId) - 1
                putLong(LOCAL_ID_KEY, lastLocalId)
            }
        }

        lastLocalId.toString()
    }

    private fun SharedPreferences.initIfNeeded() {
        if (!inited) {
            inited = true

            val notSentMessagesJson = getString(NOT_SENT_MESSAGES_KEY, null)

            if (notSentMessagesJson != null) {
                val notSentMessagesArray =
                    gson.fromJson(notSentMessagesJson, Array<NotSentMessage>::class.java)
                notSentMessagesArray.forEach {
                    notSentMessages[it.localId] = it
                    it.localId to it
                }
            }
            val draftText = getString(DRAFT_TEXT_KEY, "") ?: ""
            val attachments = getString(DRAFT_ATTACHMENTS_KEY, null)
            val files = if (attachments == null) {
                getStringSet(DRAFT_FILES_KEY, emptySet()).orEmpty().mapNotNull {
                    valueOrNull { UsedeskFileInfo.create(appContext, it.toUri()) }
                }
            } else {
                gson.fromJson(attachments, Array<DraftAttachment>::class.java).map {
                    UsedeskFileInfo(it.uri.toUri(), it.type, it.name)
                }
            }
            messageDraft = UsedeskMessageDraft(draftText, files)
        }
    }

    private fun toMessage(clientMessageClient: UsedeskMessageOwner.Client): NotSentMessage =
        when (clientMessageClient) {
            is UsedeskMessageClientText -> NotSentMessage(
                clientMessageClient.localId,
                text = clientMessageClient.text
            )
            is UsedeskMessageClientVideo -> NotSentMessage(
                clientMessageClient.localId,
                video = fileToJson(clientMessageClient.file)
            )
            is UsedeskMessageClientAudio -> NotSentMessage(
                clientMessageClient.localId,
                audio = fileToJson(clientMessageClient.file)
            )
            is UsedeskMessageClientImage -> NotSentMessage(
                clientMessageClient.localId,
                image = fileToJson(clientMessageClient.file)
            )
            is UsedeskMessageClientFile -> NotSentMessage(
                clientMessageClient.localId,
                file = fileToJson(clientMessageClient.file)
            )
        }

    private fun toClientMessage(notSentMessage: NotSentMessage): UsedeskMessageOwner.Client =
        when {
            notSentMessage.text != null -> UsedeskMessageClientText(
                notSentMessage.localId,
                Calendar.getInstance(),
                notSentMessage.text,
                messageResponseConverter.convertText(notSentMessage.text),
                UsedeskMessageOwner.Client.Status.SEND_FAILED
            )
            notSentMessage.image != null -> UsedeskMessageClientImage(
                notSentMessage.localId,
                Calendar.getInstance(),
                jsonToFile(notSentMessage.image),
                UsedeskMessageOwner.Client.Status.SEND_FAILED
            )
            notSentMessage.video != null -> UsedeskMessageClientVideo(
                notSentMessage.localId,
                Calendar.getInstance(),
                jsonToFile(notSentMessage.video),
                UsedeskMessageOwner.Client.Status.SEND_FAILED
            )
            notSentMessage.audio != null -> UsedeskMessageClientAudio(
                notSentMessage.localId,
                Calendar.getInstance(),
                jsonToFile(notSentMessage.audio),
                UsedeskMessageOwner.Client.Status.SEND_FAILED
            )
            notSentMessage.file != null -> UsedeskMessageClientFile(
                notSentMessage.localId,
                Calendar.getInstance(),
                jsonToFile(notSentMessage.file),
                UsedeskMessageOwner.Client.Status.SEND_FAILED
            )
            else -> throw RuntimeException("Empty message")
        }

    private fun fileToJson(file: UsedeskFile): String = gson.toJson(file)

    private fun jsonToFile(fileJson: String): UsedeskFile = gson.fromJson(
        fileJson,
        UsedeskFile::class.java
    )

    companion object {
        private const val PREF_NAME = "UsedeskMessagesRepository"

        private const val LOCAL_ID_KEY = "localIdKey"
        private const val NOT_SENT_MESSAGES_KEY = "notSentMessagesKey"
        private const val DRAFT_TEXT_KEY = "draftTextKey"
        private const val DRAFT_ATTACHMENTS_KEY = "draftAttachments"
        private const val DRAFT_FILES_KEY = "draftFilesKey"
    }

    private class DraftAttachment(
        @SerializedName("uri") val uri: String,
        @SerializedName("type") val type: String,
        @SerializedName("name") val name: String
    )

    private class NotSentMessage(
        @SerializedName("local_id") val localId: String,
        @SerializedName("text") val text: String? = null,
        @SerializedName("file") val file: String? = null,
        @SerializedName("image") val image: String? = null,
        @SerializedName("audio") val audio: String? = null,
        @SerializedName("video") val video: String? = null
    )
}
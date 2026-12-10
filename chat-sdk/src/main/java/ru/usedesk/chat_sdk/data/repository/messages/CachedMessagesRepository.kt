
package ru.usedesk.chat_sdk.data.repository.messages

import android.net.Uri
import kotlinx.coroutines.Deferred
import ru.usedesk.chat_sdk.data.repository.QueuedMessage
import ru.usedesk.chat_sdk.entity.UsedeskFileInfo
import ru.usedesk.chat_sdk.entity.UsedeskMessage
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientText
import ru.usedesk.chat_sdk.entity.UsedeskMessageDraft
import ru.usedesk.chat_sdk.entity.UsedeskMessageOwner

internal interface CachedMessagesRepository {

    fun enqueueDraftSend(send: suspend () -> List<QueuedMessage>): Deferred<List<QueuedMessage>>

    suspend fun setDraftFromCaller(snapshot: UsedeskMessageDraft): Deferred<Unit>?

    suspend fun awaitDraftChanges()

    suspend fun getNotSentMessages(): List<UsedeskMessageOwner.Client>

    suspend fun addNotSentMessage(notSentMessage: UsedeskMessageOwner.Client)

    suspend fun removeNotSentMessage(localId: String)

    suspend fun retryFile(message: UsedeskMessage.File): QueuedMessage

    suspend fun removeFileFromCache(uri: Uri)

    suspend fun queueFile(
        fileInfo: UsedeskFileInfo,
        localId: String
    ): QueuedMessage

    suspend fun takeDraftForSending(
        createText: (String, String) -> UsedeskMessageClientText
    ): List<QueuedMessage>

    suspend fun setMessageDraft(messageDraft: UsedeskMessageDraft)

    suspend fun getMessageDraft(): UsedeskMessageDraft

    suspend fun getNextLocalId(): String
}
package ru.usedesk.chat_sdk.data.repository.messages

import android.net.Uri
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.usedesk.chat_sdk.data.repository.QueuedMessage
import ru.usedesk.chat_sdk.data.repository.api.loader.file.FileLoader
import ru.usedesk.chat_sdk.entity.UsedeskChatConfiguration
import ru.usedesk.chat_sdk.entity.UsedeskFile
import ru.usedesk.chat_sdk.entity.UsedeskFileInfo
import ru.usedesk.chat_sdk.entity.UsedeskMessage
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientAudio
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientFile
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientImage
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientText
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientVideo
import ru.usedesk.chat_sdk.entity.UsedeskMessageDraft
import ru.usedesk.chat_sdk.entity.UsedeskMessageOwner
import java.io.File
import java.util.Calendar

internal class CachedMessagesRepositoryImpl private constructor(
    private val configuration: UsedeskChatConfiguration,
    private val messagesRepository: UsedeskMessagesRepository,
    private val fileLoader: FileLoader,
    private val mutex: Mutex
) : CachedMessagesRepository {

    constructor(
        configuration: UsedeskChatConfiguration,
        messagesRepository: UsedeskMessagesRepository,
        fileLoader: FileLoader
    ) : this(configuration, messagesRepository, fileLoader, Mutex())

    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private class PendingCopy(val result: Deferred<Uri?>) {
        val outgoing = mutableMapOf<String, UsedeskMessage.File>()
    }

    private val copiesInProgress = mutableMapOf<Uri, PendingCopy>()
    private val readyCopies = mutableMapOf<Uri, Uri>()
    @Volatile
    private lateinit var draft: UsedeskMessageDraft

    private class DraftChange(var visible: UsedeskMessageDraft, var pendingEdit: Boolean) {
        lateinit var result: Deferred<*>
    }
    private var lastDraftChange: DraftChange? = null

    private val outgoingSources = mutableMapOf<String, Uri>()
    private var initialized = false
    private var activeOperations = 0
    private var superseded = false

    override fun enqueueDraftSend(send: suspend () -> List<QueuedMessage>) = synchronized(sessions) {
        enqueue(DraftChange(UsedeskMessageDraft(), pendingEdit = false)) { send() }
    }

    override suspend fun setDraftFromCaller(snapshot: UsedeskMessageDraft): Deferred<Unit>? {
        synchronized(sessions) {
            val last = lastDraftChange
            if (last?.pendingEdit == true) {
                last.visible = snapshot
                return null
            }
            if (last != null || !mutex.tryLock()) {
                return enqueue(DraftChange(snapshot, pendingEdit = true)) { setMessageDraft(it) }
            }
            beginOperation()
        }
        try {
            if (!initialized) restoreDraft()
            replaceDraft(snapshot)
        } finally {
            mutex.unlock()
            endOperation()
        }
        return null
    }

    private fun <T> enqueue(item: DraftChange, task: suspend (UsedeskMessageDraft) -> T): Deferred<T> {
        beginOperation()
        val previous = lastDraftChange?.result
        val result = ioScope.async(start = CoroutineStart.LAZY) {
            previous?.join()
            val snapshot = synchronized(sessions) {
                item.pendingEdit = false
                item.visible
            }
            task(snapshot)
        }
        item.result = result
        lastDraftChange = item
        result.invokeOnCompletion {
            synchronized(sessions) {
                if (lastDraftChange === item) lastDraftChange = null
                endOperation()
            }
        }
        result.start()
        return result
    }

    override suspend fun awaitDraftChanges() {
        synchronized(sessions) { lastDraftChange?.result }?.join()
    }

    private suspend inline fun <T> withCache(action: () -> T): T {
        beginOperation()
        try {
            return mutex.withLock {
                if (!initialized) restoreDraft()
                action()
            }
        } finally {
            endOperation()
        }
    }

    private suspend fun restoreDraft() {
        val restored = messagesRepository.getDraft()
        val files = if (configuration.cacheMessagesWithFile) restored.files.filter {
            it.uri.scheme == "content" || it.uri.isReadableFile()
        } else emptyList()
        draft = restored.copy(files = files)
        for (file in files) {
            if (fileLoader.isStoredCopy(file.uri)) readyCopies[file.uri] = file.uri
            else startCopy(file.uri)
        }
        persistDraft()
        initialized = true
    }

    private fun beginOperation() {
        synchronized(sessions) {
            activeOperations++
            if (!superseded) sessions.add(this)
        }
    }

    private fun endOperation() {
        synchronized(sessions) {
            if (--activeOperations == 0) sessions.remove(this)
        }
    }

    private fun outgoingFile(info: UsedeskFileInfo, localId: String): UsedeskMessage.File {
        val createdAt = Calendar.getInstance()
        val file = UsedeskFile.create(info.uri.toString(), info.type, "", info.name)
        val status = UsedeskMessageOwner.Client.Status.SENDING
        return when {
            info.isImage() -> UsedeskMessageClientImage(localId, createdAt, file, status)
            info.isVideo() -> UsedeskMessageClientVideo(localId, createdAt, file, status)
            info.isAudio() -> UsedeskMessageClientAudio(localId, createdAt, file, status)
            else -> UsedeskMessageClientFile(localId, createdAt, file, status)
        }
    }

    override suspend fun queueFile(fileInfo: UsedeskFileInfo, localId: String): QueuedMessage =
        withCache {
            prepareFile(outgoingFile(fileInfo, localId)).also { messagesRepository.addNotSentMessage(it.message) }
        }

    override suspend fun retryFile(message: UsedeskMessage.File): QueuedMessage =
        withCache {
            prepareFile(message).also { replaceNotSentMessage(it.message) }
        }

    private fun prepareFile(message: UsedeskMessage.File): QueuedMessage {
        val localId = (message as UsedeskMessageOwner.Client).localId
        val uri = outgoingSources.getOrPut(localId) {
            val selected = message.file.content.toUri()
            if (selected.scheme == "file" && selected !in readyCopies) {
                readyCopies.entries.firstOrNull { it.value == selected }?.key ?: selected
            } else selected
        }
        val cached = readyCopies[uri]?.takeIf { it.isReadableFile() }
        val outgoing = if (cached == null) message else {
            message.withFileStatus(UsedeskMessageOwner.Client.Status.SENDING, message.file.copy(content = cached.toString()))
        } as UsedeskMessageOwner.Client
        if (cached != null) return QueuedMessage(outgoing)

        val pending = startCopy(uri)
        pending.outgoing[outgoing.localId] = message
        return QueuedMessage(outgoing, pending.result)
    }

    override suspend fun takeDraftForSending(
        createText: (String, String) -> UsedeskMessageClientText
    ): List<QueuedMessage> = withCache {
        val queued = mutableListOf<QueuedMessage>()
        val text = draft.text.trim()
        if (text.isNotEmpty()) {
            val message = createText(text, getNextLocalId())
            queued.add(QueuedMessage(message))
        }
        for (file in draft.files) {
            queued.add(prepareFile(outgoingFile(file, getNextLocalId())))
        }
        if (messagesRepository is MessagesRepository) {
            messagesRepository.enqueueDraft(queued.map { it.message })
        } else {
            queued.forEach { messagesRepository.addNotSentMessage(it.message) }
            messagesRepository.setDraft(UsedeskMessageDraft())
        }
        draft = UsedeskMessageDraft()
        queued
    }

    override suspend fun getNotSentMessages(): List<UsedeskMessageOwner.Client> {
        return withCache { messagesRepository.getNotSentMessages() }
    }

    override suspend fun addNotSentMessage(notSentMessage: UsedeskMessageOwner.Client) {
        messagesRepository.addNotSentMessage(notSentMessage)
    }

    private suspend fun replaceNotSentMessage(message: UsedeskMessageOwner.Client) {
        if (messagesRepository !is MessagesRepository) {
            messagesRepository.removeNotSentMessage(message.localId)
        }
        messagesRepository.addNotSentMessage(message)
    }

    override suspend fun removeNotSentMessage(localId: String) {
        withCache {
            messagesRepository.removeNotSentMessage(localId)
            outgoingSources.remove(localId)
            copiesInProgress.values.forEach { it.outgoing.remove(localId) }
        }
    }

    private fun Uri.isReadableFile(): Boolean =
        scheme == "file" && path?.let { File(it).run { isFile && canRead() } } == true

    private fun startCopy(uri: Uri): PendingCopy {
        copiesInProgress[uri]?.let { return it }
        beginOperation()
        val result = ioScope.async {
            try {
                val cached = fileLoader.save(uri) ?: return@async null
                mutex.withLock {
                    val outgoing = copiesInProgress.getValue(uri).outgoing
                    val selected = draft.files.any { it.uri == uri }
                    if (synchronized(sessions) { superseded } || (outgoing.isEmpty() && !selected)) {
                        if (cached != uri) fileLoader.remove(cached)
                        return@withLock null
                    }
                    for (file in outgoing.values) {
                        val ready = file.withFileStatus(
                            UsedeskMessageOwner.Client.Status.SENDING,
                            file.file.copy(content = cached.toString())
                        )
                        replaceNotSentMessage(ready as UsedeskMessageOwner.Client)
                    }
                    readyCopies[uri] = cached
                    if (selected) persistDraft()
                    cached
                }
            } finally {
                withContext(NonCancellable) {
                    mutex.withLock {
                        copiesInProgress.remove(uri)
                        endOperation()
                    }
                }
            }
        }
        return PendingCopy(result).also { copiesInProgress[uri] = it }
    }

    private suspend fun persistDraft() {
        val files = if (configuration.cacheMessagesWithFile) draft.files.mapNotNull { file ->
            readyCopies[file.uri]?.takeIf { it.isReadableFile() }?.let { file.copy(uri = it) }
        } else emptyList()
        messagesRepository.setDraft(draft.copy(files = files))
    }

    override suspend fun removeFileFromCache(uri: Uri) = withCache { removeUnusedCopy(uri) }

    private suspend fun removeUnusedCopy(uri: Uri) {
        val cached = readyCopies[uri] ?: uri
        if (draft.files.any { it.uri == cached || readyCopies[it.uri] == cached }) return
        if (outgoingSources.values.any { it == cached || readyCopies[it] == cached }) return
        val referenced = messagesRepository.getNotSentMessages().any {
            it is UsedeskMessage.File && it.file.content == cached.toString()
        }
        if (referenced) return
        readyCopies.entries.removeAll { it.value == cached }
        fileLoader.remove(cached)
    }

    override suspend fun setMessageDraft(messageDraft: UsedeskMessageDraft) = withCache {
        replaceDraft(messageDraft)
    }

    private suspend fun replaceDraft(messageDraft: UsedeskMessageDraft) {
        val previous = draft.files
        val sources = previous.associateBy { readyCopies[it.uri] ?: it.uri }
        draft = messageDraft.copy(files = messageDraft.files.map { file ->
            sources[file.uri]?.let { file.copy(uri = it.uri) } ?: file
        })
        if (configuration.cacheMessagesWithFile) {
            val previouslySelected = previous.mapTo(hashSetOf()) { it.uri }
            for (file in draft.files) {
                val cached = readyCopies[file.uri]
                if ((cached == null && file.uri !in previouslySelected) ||
                    (cached != null && !cached.isReadableFile() && cached != file.uri)
                ) startCopy(file.uri)
            }
        }
        persistDraft()
        val retained = draft.files.mapTo(hashSetOf()) { it.uri }
        previous.filter { it.uri !in retained }.forEach { removeUnusedCopy(it.uri) }
    }

    override suspend fun getMessageDraft(): UsedeskMessageDraft {
        val acquired = synchronized(sessions) {
            lastDraftChange?.let { return it.visible }
            if (mutex.tryLock()) {
                beginOperation()
                true
            } else {
                if (::draft.isInitialized) return draft
                false
            }
        }
        if (!acquired) return withCache { readDraft() }
        return try {
            if (!initialized) restoreDraft()
            readDraft()
        } finally {
            mutex.unlock()
            endOperation()
        }
    }

    private suspend fun readDraft(): UsedeskMessageDraft {
        val remaining = draft.files.filterNot { file ->
            readyCopies[file.uri] == file.uri && !file.uri.isReadableFile()
        }
        if (remaining.size != draft.files.size) {
            draft = draft.copy(files = remaining)
            persistDraft()
        }
        return draft.copy(files = remaining.map { file ->
            val cached = readyCopies[file.uri] ?: return@map file
            if (cached.isReadableFile()) file.copy(uri = cached)
            else {
                startCopy(file.uri)
                file
            }
        })
    }

    override suspend fun getNextLocalId() = messagesRepository.getNextLocalId()

    private fun usesStorage(config: UsedeskChatConfiguration, storage: UsedeskMessagesRepository) =
        configuration.clientId == config.clientId &&
                (messagesRepository === storage || (messagesRepository is MessagesRepository && storage is MessagesRepository))

    private fun canResume(config: UsedeskChatConfiguration) =
        configuration.cacheMessagesWithFile == config.cacheMessagesWithFile &&
                configuration.companyId == config.companyId && configuration.channelId == config.channelId &&
                configuration.urlChat == config.urlChat && configuration.urlChatApi == config.urlChatApi

    companion object {
        private val sessions = mutableSetOf<CachedMessagesRepositoryImpl>()

        fun open(
            configuration: UsedeskChatConfiguration,
            storage: UsedeskMessagesRepository,
            fileLoader: FileLoader
        ): CachedMessagesRepositoryImpl = synchronized(sessions) {
            val previous = sessions.lastOrNull { it.usesStorage(configuration, storage) }
            if (previous != null && !previous.superseded && previous.canResume(configuration)) {
                previous
            } else {
                previous?.superseded = true
                CachedMessagesRepositoryImpl(configuration, storage, fileLoader, previous?.mutex ?: Mutex())
            }
        }
    }
}

internal fun UsedeskMessage.File.withFileStatus(
    status: UsedeskMessageOwner.Client.Status,
    attachment: UsedeskFile = file
): UsedeskMessage.File = when (this) {
    is UsedeskMessageClientAudio -> copy(file = attachment, status = status)
    is UsedeskMessageClientVideo -> copy(file = attachment, status = status)
    is UsedeskMessageClientImage -> copy(file = attachment, status = status)
    is UsedeskMessageClientFile -> copy(file = attachment, status = status)
    else -> error("Expected an outgoing attachment")
}

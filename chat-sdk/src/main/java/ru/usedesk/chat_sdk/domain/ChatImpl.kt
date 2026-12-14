package ru.usedesk.chat_sdk.domain

import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.usedesk.chat_sdk.data.repository.AdditionalFieldsInteractor
import ru.usedesk.chat_sdk.data.repository.AdditionalFieldsRepository
import ru.usedesk.chat_sdk.data.repository.InitClientMessageRepository
import ru.usedesk.chat_sdk.data.repository.QueuedMessage
import ru.usedesk.chat_sdk.data.repository.ToSend
import ru.usedesk.chat_sdk.data.repository.ToSendRepository
import ru.usedesk.chat_sdk.data.repository.api.ChatApi
import ru.usedesk.chat_sdk.data.repository.api.ChatApi.LoadPreviousMessageResponse
import ru.usedesk.chat_sdk.data.repository.api.ChatApi.SendFileResponse
import ru.usedesk.chat_sdk.data.repository.api.ChatApi.SendOfflineFormResponse
import ru.usedesk.chat_sdk.data.repository.api.ChatApi.SocketSendResponse
import ru.usedesk.chat_sdk.data.repository.api.loader.socket._entity.SocketResponse.AddMessage
import ru.usedesk.chat_sdk.data.repository.api.loader.socket._entity.SocketResponse.ChangeMessage.Change
import ru.usedesk.chat_sdk.data.repository.configuration.UserInfoRepository
import ru.usedesk.chat_sdk.data.repository.form.FormRepository
import ru.usedesk.chat_sdk.data.repository.form.definition
import ru.usedesk.chat_sdk.data.repository.form.toFieldText
import ru.usedesk.chat_sdk.data.repository.form.FormRepository.LoadFormResponse
import ru.usedesk.chat_sdk.data.repository.form.FormRepository.SendFormResponse
import ru.usedesk.chat_sdk.data.repository.messages.CachedMessagesRepository
import ru.usedesk.chat_sdk.data.repository.messages.withFileStatus
import ru.usedesk.chat_sdk.data.repository.thumbnail.ThumbnailRepository
import ru.usedesk.chat_sdk.di.Release
import ru.usedesk.chat_sdk.domain.UsedeskChat.IFileUploadProgressListener
import ru.usedesk.chat_sdk.domain.UsedeskChat.Model
import ru.usedesk.chat_sdk.domain.UsedeskChat.SendOfflineFormResult
import ru.usedesk.chat_sdk.entity.ChatInited
import ru.usedesk.chat_sdk.entity.operatorCommentId
import ru.usedesk.chat_sdk.entity.UsedeskActionListener
import ru.usedesk.chat_sdk.entity.UsedeskConnectionState
import ru.usedesk.chat_sdk.entity.UsedeskFileInfo
import ru.usedesk.chat_sdk.entity.UsedeskForm
import ru.usedesk.chat_sdk.entity.UsedeskMessage
import ru.usedesk.chat_sdk.entity.UsedeskMessageAgentText
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientText
import ru.usedesk.chat_sdk.entity.UsedeskMessageDraft
import ru.usedesk.chat_sdk.entity.UsedeskMessageOwner
import ru.usedesk.chat_sdk.entity.UsedeskOfflineForm
import ru.usedesk.chat_sdk.entity.UsedeskOfflineFormSettings
import ru.usedesk.chat_sdk.entity.UsedeskOfflineFormSettings.WorkType
import ru.usedesk.common_sdk.entity.UsedeskEvent
import javax.inject.Inject
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

internal class ChatImpl @Inject constructor(
    private val apiRepository: ChatApi,
    private val history: AgentMessageHistory,
    private val cachedMessagesRepository: CachedMessagesRepository,
    private val formRepository: FormRepository,
    private val thumbnailRepository: ThumbnailRepository,
    private val additionalFieldsRepository: AdditionalFieldsRepository,
    private val additionalFieldsInteractor: AdditionalFieldsInteractor,
    private val toSendRepository: ToSendRepository,
    private val initClientMessageRepository: InitClientMessageRepository,
    private val initClientMessageInteractor: InitClientMessageInteractor,
    private val userInfoRepository: UserInfoRepository,
) : UsedeskChat, Release {

    private val changedFormIds = mutableSetOf<String>()
    private val modelFlow = MutableStateFlow(
        Model(clientToken = userInfoRepository.getConfiguration().clientToken.orEmpty())
    )

    private val actionListeners = ActionListeners()

    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var reconnectJob: Job? = null
    private val firstMessageMutex = Mutex()
    private val outboxMutex = Mutex()
    // Draft rows are visible immediately, even while earlier direct sends are still in the queue.
    private val draftIdsAwaitingDispatch = mutableSetOf<String>()
    private var firstMessageGate: CompletableDeferred<Unit>? = CompletableDeferred(Unit)

    private var chatInited: ChatInited? = null
    private var offlineFormToChat = false

    private var initedNotSentMessages = listOf<UsedeskMessage>()

    private var previousMessagesLoadingJob: Job? = null
    private var refreshOlderJob: Job? = null

    private val fileUploadProgressListeners =
        ConcurrentHashMap<String, CopyOnWriteArraySet<IFileUploadProgressListener>>()

    init {
        ioScope.launch {
            userInfoRepository.clientTokenFlowNotNull.collect { clientToken ->
                setModel { copy(clientToken = clientToken) }
            }
        }

        ioScope.launch {
            additionalFieldsInteractor.initAdditionalFields()
        }

        ioScope.launch(start = CoroutineStart.UNDISPATCHED) {
            toSendRepository.toSendFlow.collect {
                it.prepareToSend()
            }
        }

        ioScope.launch(start = CoroutineStart.UNDISPATCHED) {
            toSendRepository.toSendTextFlow.collect {
                doSendText(it)
            }
        }

        ioScope.launch(start = CoroutineStart.UNDISPATCHED) {
            toSendRepository.toSendFileFlow.collect {
                doSendFile(it)
            }
        }

        ioScope.launch {
            var oldModel: Model? = null
            modelFlow.collect { model ->
                actionListeners.onModelUpdated(oldModel, model)
                oldModel = model
            }
        }

        ioScope.launch {
            thumbnailRepository.thumbnailMapFlow.collect {
                setModel { copy(thumbnailMap = it) }
            }
        }

        launchConnect()
    }

    private fun launchConnect() {
        ioScope.launch {
            firstMessageMutex.withLock {
                val gate = firstMessageGate
                if (gate == null || gate.isCompleted) {
                    firstMessageGate = CompletableDeferred(Unit)
                }
            }

            val configuration = userInfoRepository.getConfiguration()
            apiRepository.connect(
                configuration = configuration,
                eventListener = EventListener(),
            )
        }
    }

    private fun connect() {
        synchronized(history) {
            if (modelFlow.value.connectionState != UsedeskConnectionState.DISCONNECTED) return
            setModel { copy(connectionState = UsedeskConnectionState.RECONNECTING) }
        }
        reconnectJob?.cancel()
        launchConnect()
    }

    private fun setModel(onUpdate: Model.() -> Model) = synchronized(history) {
        modelFlow.value = modelFlow.value.onUpdate()
    }

    private fun updateHistory(transform: (List<UsedeskMessage>) -> List<UsedeskMessage>) = synchronized(history) {
        val old = modelFlow.value
        val rows = transform(old.messages)
        if (rows === old.messages) return@synchronized
        if (rows == old.messages) {
            rows.forEachIndexed { index, row -> old.messages[index].operatorCommentId = row.operatorCommentId }
            return@synchronized
        }
        val oldVideos = old.messages.filterIsInstance<UsedeskMessage.File>().toHashSet()
        rows.filterIsInstance<UsedeskMessage.File>().filter { it.file.isVideo() && it !in oldVideos }
            .forEach(thumbnailRepository::loadThumbnail)

        val previous = old.messages.formDefinitions()
        val forms = if (previous.isEmpty() && old.formMap.isEmpty()) old.formMap else {
            val current = rows.formDefinitions()
            for ((id, definition) in previous) {
                if (definition != current[id]) changedFormIds.add(id)
            }
            old.formMap.filterKeys { previous[it] == current[it] }
        }
        setModel { copy(messages = rows, formMap = forms) }
    }

    private fun List<UsedeskMessage>.formDefinitions() = asSequence()
        .filterIsInstance<UsedeskMessageAgentText>()
        .filter { it.fieldsInfo.isNotEmpty() }
        .associate { it.id to it.fieldsInfo }

    private fun onMessageUpdate(message: UsedeskMessage) {
        if (message is UsedeskMessage.File && message.file.isVideo()) {
            thumbnailRepository.loadThumbnail(message)
        }
        setModel {
            copy(messages = messages.map {
                when {
                    message is UsedeskMessageOwner.Client && it.isPending(message.localId) -> message
                    else -> it
                }
            })
        }
    }

    private fun UsedeskMessage.isPending(localId: String) = this is UsedeskMessageOwner.Client &&
            this.localId == localId && status != UsedeskMessageOwner.Client.Status.SUCCESSFULLY_SENT

    private fun onMessagesNew(
        new: List<UsedeskMessage>,
        localId: String? = null,
        beforeQueuedDrafts: Boolean = false
    ) {
        new.forEach {
            if (it is UsedeskMessage.File && it.file.isVideo()) {
                thumbnailRepository.loadThumbnail(it)
            }
        }
        setModel {
            if (localId == null) {
                val index = if (beforeQueuedDrafts && draftIdsAwaitingDispatch.isNotEmpty()) messages.indexOfFirst {
                    it is UsedeskMessageOwner.Client && it.localId in draftIdsAwaitingDispatch
                } else -1
                val rows = if (index < 0) messages + new else messages.toMutableList().apply { addAll(index, new) }
                return@setModel copy(messages = rows, inited = true)
            }
            val pending = messages.indexOfFirst { it.isPending(localId) }
            val remaining = new.toMutableList()
            val reconciled = messages.map { existing ->
                if (existing is UsedeskMessageOwner.Client &&
                    existing.status == UsedeskMessageOwner.Client.Status.SUCCESSFULLY_SENT
                ) {
                    val part = remaining.indexOfFirst { it.id == existing.id && it.javaClass == existing.javaClass }
                    if (part >= 0) remaining.removeAt(part) else existing
                } else existing
            }
            val rows = if (pending < 0) reconciled + remaining else
                reconciled.take(pending) + remaining + reconciled.drop(pending + 1)
            copy(messages = rows, inited = true)
        }
    }

    override fun addActionListener(listener: UsedeskActionListener) {
        actionListeners.add(listener)
        listener.onModelUpdated(null, modelFlow.value)
    }

    override fun removeActionListener(listener: UsedeskActionListener) {
        actionListeners.remove(listener)
    }

    override fun isNoListeners(): Boolean = actionListeners.isNoListeners()

    override fun send(
        textMessage: String,
        localId: String?
    ) {
        toSendRepository.addToSend(ToSend.Text(textMessage, localId))
    }

    private suspend fun ToSend.prepareToSend() {
        when (this) {
            is ToSend.Draft -> {
                val queued = try {
                    messages.await()
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    return
                }
                synchronized(history) { queued.forEach { draftIdsAwaitingDispatch.remove(it.message.localId) } }
                queued.forEach { sendPrepared(it) }
            }
            is ToSend.File -> {
                val queued = outboxMutex.withLock {
                    cachedMessagesRepository.queueFile(file, getNextLocalId(localId)).also {
                        onMessagesNew(new = listOf(it.message as UsedeskMessage), beforeQueuedDrafts = true)
                    }
                }
                sendPrepared(queued)
            }
            is ToSend.Text -> {
                val message = this.text.trim()
                if (message.isNotEmpty()) {
                    val sendingMessage = createSendingMessage(message, getNextLocalId(localId))
                    onMessagesNew(new = listOf(sendingMessage), beforeQueuedDrafts = true)
                    sendText(sendingMessage)
                }
            }
        }
    }

    private suspend fun sendPrepared(queued: QueuedMessage) {
        when (val message = queued.message) {
            is UsedeskMessageClientText -> toSendRepository.toSendText(message)
            is UsedeskMessage.File -> {
                val pending = queued.copy
                val ready = if (pending == null) message else {
                    val uri = try {
                        pending.await()
                    } catch (e: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        null
                    }
                    if (uri == null) {
                        onMessageUpdate(message.withFileStatus(UsedeskMessageOwner.Client.Status.SEND_FAILED))
                        return
                    }
                    message.withFileStatus(message.status, message.file.copy(content = uri.toString()))
                        .also(::onMessageUpdate)
                }
                toSendRepository.toSendFile(ready)
            }
        }
    }

    override fun send(
        fileInfo: UsedeskFileInfo,
        localId: String?
    ) {
        toSendRepository.addToSend(ToSend.File(fileInfo, localId))
    }

    override fun addFileUploadProgressListener(
        localMessageId: String,
        listener: IFileUploadProgressListener
    ) {
        val listeners = fileUploadProgressListeners[localMessageId]
            ?: CopyOnWriteArraySet<IFileUploadProgressListener>().let {
                fileUploadProgressListeners.putIfAbsent(localMessageId, it) ?: it
            }
        listeners.add(listener)
    }

    override fun removeFileUploadProgressListener(
        localMessageId: String,
        listener: IFileUploadProgressListener
    ) {
        fileUploadProgressListeners[localMessageId]?.remove(listener)
    }

    override fun send(fileInfoList: Collection<UsedeskFileInfo>) {
        fileInfoList.forEach { send(it) }
    }

    private suspend fun doSendFile(fileMessage: UsedeskMessage.File) {
        fileMessage as UsedeskMessageOwner.Client
        withFirstMessageLock(fileMessage.localId) {
            val progressFlow = MutableStateFlow(0L to 0L)
            val progressJob = ioScope.launch {
                progressFlow.collect { progress ->
                    if (progress.second != 0L) {
                        fileUploadProgressListeners[fileMessage.localId]?.forEach {
                            it.onProgress(progress.first, progress.second)
                        }
                    }
                }
            }
            val configuration = userInfoRepository.getConfiguration()
            val response = try {
                apiRepository.sendFile(
                    configuration,
                    UsedeskFileInfo(
                        fileMessage.file.content.toUri(),
                        fileMessage.file.type,
                        fileMessage.file.name
                    ),
                    fileMessage.localId,
                    progressFlow
                )
            } finally {
                progressJob.cancel()
            }
            when (response) {
                is SendFileResponse.Done -> {
                    cachedMessagesRepository.removeNotSentMessage(fileMessage.localId)
                    cachedMessagesRepository.removeFileFromCache(fileMessage.file.content.toUri())
                    additionalFieldsRepository.messageSent()
                    true
                }
                is SendFileResponse.Error -> {
                    onMessageUpdate(fileMessage.withFileStatus(UsedeskMessageOwner.Client.Status.SEND_FAILED))
                    false
                }
            }
        }
    }

    private suspend fun withFirstMessageLock(localId: String, task: suspend () -> Boolean) {
        var ownGate: CompletableDeferred<Unit>? = null
        while (true) {
            val gate = firstMessageMutex.withLock {
                val gate = firstMessageGate
                when {
                    gate == null -> null
                    gate.isCompleted -> {
                        ownGate = CompletableDeferred()
                        firstMessageGate = ownGate
                        null
                    }
                    else -> gate
                }
            } ?: break
            gate.await()
        }
        try {
            if (modelFlow.value.messages.none { it.isPending(localId) }) return
            val success = task()
            ownGate?.let { gate ->
                if (success) {
                    delay(FIRST_MESSAGE_DELAY)
                    firstMessageMutex.withLock {
                        if (firstMessageGate === gate) {
                            firstMessageGate = null
                        }
                    }
                }
            }
        } finally {
            ownGate?.complete(Unit)
        }
    }

    private suspend fun sendText(cachedMessage: UsedeskMessageClientText) {
        cachedMessagesRepository.addNotSentMessage(cachedMessage)
        toSendRepository.toSendText(cachedMessage)
    }

    private suspend fun doSendText(textMessage: UsedeskMessageClientText) {
        withFirstMessageLock(textMessage.localId) {
            when (apiRepository.sendText(textMessage)) {
                is SocketSendResponse.Done -> {
                    cachedMessagesRepository.removeNotSentMessage(textMessage.localId)
                    additionalFieldsRepository.messageSent()
                    true
                }
                is SocketSendResponse.Error -> {
                    onMessageUpdate(
                        textMessage.copy(status = UsedeskMessageOwner.Client.Status.SEND_FAILED)
                    )
                    false
                }
            }
        }
    }

    override fun loadForm(messageId: String) {
        setModel {
            val form = formMap[messageId] ?: UsedeskForm(messageId)
            val message = when (form.state) {
                UsedeskForm.State.LOADING_FAILED,
                UsedeskForm.State.NOT_LOADED -> messages.asSequence()
                    .filterIsInstance<UsedeskMessageAgentText>()
                    .firstOrNull { it.id == messageId }
                else -> null
            }
            val newForm = when (message) {
                null -> form
                else -> form.copy(state = UsedeskForm.State.LOADING).apply {
                    launchLoadForm(
                        clientToken = clientToken,
                        message = message
                    )
                }
            }
            copy(
                formMap = formMap.toMutableMap().apply {
                    this[messageId] = newForm
                }
            )
        }
    }

    private fun launchLoadForm(
        clientToken: String,
        message: UsedeskMessageAgentText
    ) {
        ioScope.launch {
            val configuration = userInfoRepository.getConfiguration()
            val response = formRepository.loadForm(
                configuration.urlChatApi,
                clientToken,
                message.id,
                message.fieldsInfo
            )
            setModel {
                val current = messages.filterIsInstance<UsedeskMessageAgentText>().firstOrNull { it.id == message.id }
                if (current == null || current.fieldsInfo != message.fieldsInfo) return@setModel this
                val form = formMap[message.id] ?: return@setModel this
                copy(
                    formMap = formMap.toMutableMap().apply {
                        this[message.id] = when (response) {
                            is LoadFormResponse.Done -> response.form
                            is LoadFormResponse.Error -> form.copy(state = UsedeskForm.State.LOADING_FAILED)
                        }
                    }
                )
            }
        }
    }

    private fun Model.acceptsForm(form: UsedeskForm): Boolean {
        if (form.id !in changedFormIds) return true
        val fields = messages.filterIsInstance<UsedeskMessageAgentText>()
            .firstOrNull { it.id == form.id }?.fieldsInfo.orEmpty()
        if (fields.isEmpty()) return false
        val loaded = formMap[form.id]?.takeIf { it.fields.isNotEmpty() }
        if (loaded != null) return form.definition() == loaded.definition()
        if (fields.any { it.id.all(Char::isDigit) }) return false
        val expected = UsedeskForm(form.id, fields.map { it.toFieldText() })
        return form.definition() == expected.definition()
    }

    override fun saveForm(form: UsedeskForm) {
        setModel {
            if (!acceptsForm(form)) return@setModel this
            copy(
                formMap = formMap.toMutableMap().apply {
                    this[form.id] = form
                }
            )
        }
        ioScope.launch { persistForm(form) }
    }

    private suspend fun persistForm(form: UsedeskForm) {
        formRepository.saveForm(form) {
            val current = modelFlow.value.formMap[form.id]
            current?.fields == form.fields && (current.state == UsedeskForm.State.SENT) == (form.state == UsedeskForm.State.SENT)
        }
    }

    override fun send(form: UsedeskForm) {
        setModel {
            if (!acceptsForm(form)) return@setModel this
            when (formMap[form.id]?.state) {
                UsedeskForm.State.NOT_LOADED,
                UsedeskForm.State.LOADING_FAILED,
                UsedeskForm.State.SENDING -> this
                else -> {
                    val validatedForm = formRepository.validateForm(form)
                    val hasError = validatedForm.fields.any { it.hasError }
                            || validatedForm.fields.all {
                        when (it) {
                            is UsedeskForm.Field.CheckBox -> !it.checked
                            is UsedeskForm.Field.List -> it.selected == null
                            is UsedeskForm.Field.Text -> it.text.isEmpty()
                        }
                    }
                    if (!hasError) {
                        launchSendForm(clientToken, validatedForm)
                    }
                    copy(
                        formMap = formMap.toMutableMap().apply {
                            this[form.id] = validatedForm.copy(
                                state = when {
                                    hasError -> UsedeskForm.State.LOADED
                                    else -> UsedeskForm.State.SENDING
                                }
                            )
                        }
                    )
                }
            }
        }
    }

    private fun launchSendForm(
        clientToken: String,
        form: UsedeskForm
    ) {
        ioScope.launch {
            val configuration = userInfoRepository.getConfiguration()
            val response = formRepository.sendForm(
                configuration.urlChatApi,
                clientToken,
                form
            )
            val newForm = when (response) {
                is SendFormResponse.Done -> response.form
                is SendFormResponse.Error -> form.copy(state = UsedeskForm.State.SENDING_FAILED)
            }
            setModel {
                if (formMap[form.id] != form.copy(state = UsedeskForm.State.SENDING)) return@setModel this
                copy(
                    formMap = formMap.toMutableMap().apply {
                        this[form.id] = newForm
                    }
                )
            }
            if (response is SendFormResponse.Done) persistForm(newForm)
        }
    }

    override fun sendRating(
        agentMessage: UsedeskMessageAgentText,
        ratingId: String
    ) {
        val rating = agentMessage.rating ?: return
        val option = rating.options.firstOrNull { it.id == ratingId } ?: return

        ioScope.launch {
            when (apiRepository.sendRating(agentMessage.id, option.data)) {
                is SocketSendResponse.Done -> setModel {
                    copy(messages = messages.map { current ->
                        if (current is UsedeskMessageAgentText && current.id == agentMessage.id &&
                            current.rating?.options == rating.options
                        ) current.copy(rating = current.rating.copy(selectedId = ratingId)).also {
                            it.operatorCommentId = current.operatorCommentId
                        } else current
                    })
                }
                is SocketSendResponse.Error -> {
                    delay(REPEAT_DELAY)
                    sendRating(agentMessage, ratingId)
                }
            }
        }
    }

    override fun send(
        offlineForm: UsedeskOfflineForm,
        onResult: (SendOfflineFormResult) -> Unit
    ) {
        ioScope.launch {
            val result = when {
                offlineFormToChat -> offlineForm.run {
                    val fields = offlineForm.fields
                        .map(UsedeskOfflineForm.Field::value)
                        .filter(String::isNotEmpty)
                    val strings =
                        listOf(clientName, clientEmail, topic) + fields + offlineForm.message
                    val offlineFormMessage = strings.joinToString(separator = "\n")
                    initClientMessageRepository.offlineFormMessage = offlineFormMessage
                    chatInited?.let { initial ->
                        val hadMessages = refreshHistory(initial)
                        val metadata = initial.copy(messages = null)
                        chatInited = metadata
                        onChatInited(metadata, hadMessages)
                    }
                    SendOfflineFormResult.Done
                }
                else -> {
                    val configuration = userInfoRepository.getConfiguration()
                    val response = apiRepository.sendOfflineForm(
                        configuration = configuration,
                        offlineForm = offlineForm
                    )
                    when (response) {
                        SendOfflineFormResponse.Done -> SendOfflineFormResult.Done
                        is SendOfflineFormResponse.Error -> SendOfflineFormResult.Error
                    }
                }
            }
            ensureActive()
            onResult(result)
        }
    }

    override fun sendAgain(messageId: String) {
        ioScope.launch {
            val sending = outboxMutex.withLock {
                val message = modelFlow.value.messages.asSequence().filterIsInstance<UsedeskMessageOwner.Client>()
                    .firstOrNull { it.localId == messageId && it.status == UsedeskMessageOwner.Client.Status.SEND_FAILED }
                    ?: return@launch
                when (message) {
                    is UsedeskMessageClientText -> message.copy(status = UsedeskMessageOwner.Client.Status.SENDING)
                    is UsedeskMessage.File -> message.withFileStatus(UsedeskMessageOwner.Client.Status.SENDING)
                }.also(::onMessageUpdate)
            }
            when (sending) {
                is UsedeskMessage.File -> sendPrepared(cachedMessagesRepository.retryFile(sending))
                is UsedeskMessageClientText -> sendText(sending)
                else -> Unit
            }
        }
    }

    override fun removeMessage(messageId: String) {
        ioScope.launch {
            val pending = modelFlow.value.messages.filterIsInstance<UsedeskMessageOwner.Client>()
                .firstOrNull { it.localId == messageId && it.status != UsedeskMessageOwner.Client.Status.SUCCESSFULLY_SENT }
            val message = pending ?: cachedMessagesRepository.getNotSentMessages()
                .firstOrNull { it.localId == messageId } ?: return@launch
            cachedMessagesRepository.removeNotSentMessage(message.localId)
            if (message is UsedeskMessage.File) cachedMessagesRepository.removeFileFromCache(message.file.content.toUri())
            setModel { copy(messages = messages.filterNot { row -> row.isPending(messageId) }) }
        }
    }

    override fun setMessageDraft(messageDraft: UsedeskMessageDraft) {
        val snapshot = messageDraft.copy(files = messageDraft.files.toList())
        runBlocking { cachedMessagesRepository.setDraftFromCaller(snapshot) }
            ?.invokeOnCompletion(::onDraftFailure)
    }

    override fun getMessageDraft() = runBlocking { cachedMessagesRepository.getMessageDraft() }

    override fun sendMessageDraft() {
        val pending = cachedMessagesRepository.enqueueDraftSend {
            outboxMutex.withLock {
                cachedMessagesRepository.takeDraftForSending(::createSendingMessage).also { queued ->
                    if (queued.isNotEmpty()) synchronized(history) {
                        queued.forEach { draftIdsAwaitingDispatch.add(it.message.localId) }
                        onMessagesNew(new = queued.map { it.message as UsedeskMessage })
                    }
                }
            }
        }
        pending.invokeOnCompletion(::onDraftFailure)
        toSendRepository.addToSend(ToSend.Draft(pending))
    }

    private fun onDraftFailure(failure: Throwable?) {
        if (failure is Exception && failure !is CancellationException) actionListeners.onException(failure)
    }

    private suspend fun getNextLocalId(localId: String?) =
        localId ?: cachedMessagesRepository.getNextLocalId()

    private fun createSendingMessage(
        text: String,
        localId: String
    ) = UsedeskMessageClientText(
        localId,
        Calendar.getInstance(),
        text,
        apiRepository.convertText(text),
        UsedeskMessageOwner.Client.Status.SENDING
    )

    private fun launchPreviousMessagesLoading(oldestMessageId: String) {
        previousMessagesLoadingJob?.cancel()
        previousMessagesLoadingJob = ioScope.launch {
            while (true) {
                val configuration = userInfoRepository.getConfiguration()
                val startedAt = synchronized(history) { history.editSequence }
                val response = apiRepository.loadPreviousMessages(
                    configuration,
                    oldestMessageId
                )
                when (response) {
                    is LoadPreviousMessageResponse.Done -> synchronized(history) {
                        ensureActive()
                        updateHistory { history.prepend(it, response.comments, startedAt) }
                        setModel {
                            copy(
                                previousPageIsLoading = false,
                                previousPageIsAvailable = history.oldestCommentId != oldestMessageId &&
                                    response.comments.isNotEmpty()
                            )
                        }
                    }
                    is LoadPreviousMessageResponse.Error -> {
                        delay(REPEAT_DELAY)
                        continue
                    }
                }
                break
            }
        }
    }

    override fun loadPreviousMessagesPage() {
        synchronized(history) {
            val model = modelFlow.value
            val oldest = history.oldestCommentId ?: model.messages.firstOrNull {
                it !is UsedeskMessageOwner.Client || it.status == UsedeskMessageOwner.Client.Status.SUCCESSFULLY_SENT
            }?.let { row ->
                if (row is UsedeskMessage.File) row.file.operatorCommentId ?: row.file.content.toUri().getQueryParameter(COMMENT_ID_QUERY) ?: row.id
                else row.id
            } ?: return
            if (model.previousPageIsAvailable && !model.previousPageIsLoading) {
                setModel { copy(previousPageIsLoading = true) }
                launchPreviousMessagesLoading(oldest)
            }
        }
    }

    override fun release() {
        ioScope.cancel()
        additionalFieldsInteractor.release()
        apiRepository.disconnect()
    }

    private fun refreshOlderComments(
        firstId: String,
        latest: List<AddMessage.Message?>,
        targets: Map<String, String?>,
        gap: ((AddMessage.Message) -> Boolean)?,
        token: String
    ) {
        refreshOlderJob = ioScope.launch {
            val configuration = userInfoRepository.getConfiguration().copy(clientToken = token)
            val oldest = targets.values.mapNotNull { it?.normalizedChatTimestamp() }.minOrNull()
            val received = ArrayDeque<List<AddMessage.Message>>()
            val order = AgentMessageHistory.ServerOrder().apply { prepend(latest) }
            val found = mutableSetOf<String>()
            val visited = mutableSetOf<String>()
            val readStarts = mutableMapOf<String, Long>()
            var seekingOverlap = gap != null
            var cursor = firstId
            while (true) {
                val startedAt = synchronized(history) { history.editSequence }
                val response = apiRepository.loadPreviousMessages(configuration, cursor)
                ensureActive()
                if (response !is LoadPreviousMessageResponse.Done) {
                    delay(REPEAT_DELAY)
                    continue
                }
                visited.add(cursor)
                val page = synchronized(history) {
                    val normalized = history.normalizeSnapshot(response.comments).filterNotNull().filter { it.commentId != null }
                    order.prepend(normalized)
                    val overlap = if (seekingOverlap && gap != null) normalized.indexOfLast(gap) else -1
                    received.addFirst(normalized.filterIndexed { index, raw ->
                        val key = raw.operatorCommentId
                        val date = raw.createdAt?.normalizedChatTimestamp()
                        if (key != null) {
                            if (key in targets) found.add(key)
                            if (key !in readStarts || raw.file == null || !raw.text.isNullOrEmpty()) readStarts[key] = startedAt
                        }
                        key in targets || (date != null && oldest != null && date >= oldest) || (seekingOverlap && index > overlap)
                    })
                    if (overlap >= 0) seekingOverlap = false
                    normalized
                }
                val first = page.firstOrNull()
                val next = first?.commentId
                val date = first?.createdAt?.normalizedChatTimestamp()
                val coveredTargets = found.containsAll(targets.keys) || (oldest != null && date != null && date < oldest)
                val complete = response.comments.isEmpty() || (!seekingOverlap && coveredTargets)
                if (complete || next == null || next in visited) {
                    val checked = if (complete) targets else targets.filterKeys { it in found }
                    synchronized(history) {
                        ensureActive()
                        updateHistory { history.reconcileOlder(it, checked, received.flatten(), readStarts, order) }
                    }
                    break
                }
                cursor = next
            }
        }
    }

    private fun refreshHistory(chatInited: ChatInited): Boolean = synchronized(history) {
        refreshOlderJob?.cancel()
        val hadMessages = modelFlow.value.messages.isNotEmpty()
        chatInited.messages?.let { raw ->
            val normalized = history.normalizeSnapshot(raw)
            val limit = userInfoRepository.getConfiguration().messagesPageSize
            val previous = modelFlow.value.messages
            updateHistory { history.refreshNormalized(it, normalized, limit) }
            val first = normalized.firstNotNullOfOrNull { it?.commentId }
            if (hadMessages && first != null && (limit <= 0 || normalized.size >= limit)) {
                val gap = history.findGap(previous, normalized)
                val targets = history.olderOperators(normalized)
                if (targets.isNotEmpty() || gap != null) refreshOlderComments(first, normalized, targets, gap, chatInited.token)
            }
        }
        hadMessages
    }

    private suspend fun onChatInited(chatInited: ChatInited, needToResendMessages: Boolean) {
        userInfoRepository.setClientToken(chatInited.token)

        cachedMessagesRepository.awaitDraftChanges()
        val notSentMessages = outboxMutex.withLock {
            val unsent = cachedMessagesRepository.getNotSentMessages().filterIsInstance<UsedeskMessage>()
            setModel {
                val existing = messages.filterIsInstance<UsedeskMessageOwner.Client>().mapTo(hashSetOf()) { it.localId }
                copy(inited = true, messages = messages + unsent.filter {
                    it is UsedeskMessageOwner.Client && it.localId !in existing
                })
            }
            unsent
        }

        chatInited.clientId?.let { clientId ->
            setModel { copy(clientId = clientId) }
        }
        when {
            chatInited.waitingEmail -> {
                val response = apiRepository.setClient(userInfoRepository.getConfiguration())
                if (response is ChatApi.SetClientResponse.Done) {
                    setModel { copy(clientId = response.clientId) }
                }
            }
            else -> initClientMessageInteractor.sendInitClientMessage()
        }
        when {
            needToResendMessages -> {
                val initedNotSentIds = initedNotSentMessages.map(UsedeskMessage::id)
                notSentMessages
                    .filter { it.id !in initedNotSentIds }
                    .forEach {
                        ioScope.launch {
                            sendAgain(it.id)
                        }
                    }
            }
            else -> initedNotSentMessages = notSentMessages
        }
    }

    inner class EventListener : ChatApi.EventListener {
        override fun onConnected() {
            synchronized(history) { history.connected() }
            setModel { copy(connectionState = UsedeskConnectionState.CONNECTED) }
        }

        override fun onDisconnected() {
            reconnectJob?.cancel()
            synchronized(history) {
                refreshOlderJob?.cancel()
                previousMessagesLoadingJob?.cancel()
                previousMessagesLoadingJob = null
            }
            reconnectJob = ioScope.launch {
                delay(REPEAT_DELAY)
                connect()
            }
            setModel {
                copy(connectionState = UsedeskConnectionState.DISCONNECTED, previousPageIsLoading = false)
            }
        }

        override fun onTokenError() {
            ioScope.launch {
                val configuration = userInfoRepository.getConfiguration()
                if (!configuration.clientToken.isNullOrEmpty()) {
                    apiRepository.sendInit(configuration)
                }
            }
        }

        override fun onFeedback() {
            setModel { copy(feedbackEvent = UsedeskEvent(Unit)) }
        }

        override fun onException(exception: Exception) {
            actionListeners.onException(exception)
        }

        override fun onChatInited(chatInited: ChatInited) {
            val hadMessages = refreshHistory(chatInited)
            val metadata = chatInited.copy(messages = null)
            this@ChatImpl.chatInited = metadata
            ioScope.launch {
                this@ChatImpl.onChatInited(metadata, hadMessages)
            }
        }

        override fun onAgentMessage(message: AddMessage.Message) {
            updateHistory { history.add(it, message) }
        }

        override fun onAgentMessageChanged(change: Change) {
            updateHistory { history.change(it, change) }
        }

        override fun onMessagesNewReceived(messages: List<UsedeskMessage>, localId: String?) {
            this@ChatImpl.onMessagesNew(messages, localId)
        }

        override fun onOfflineForm(
            offlineFormSettings: UsedeskOfflineFormSettings,
            chatInited: ChatInited
        ) {
            this@ChatImpl.offlineFormToChat =
                offlineFormSettings.workType == WorkType.ALWAYS_ENABLED_CALLBACK_WITH_CHAT
            this@ChatImpl.chatInited = if (offlineFormToChat) chatInited else null
            setModel {
                copy(offlineFormSettings = offlineFormSettings)
            }
        }

        override fun onSetEmailSuccess() {
            initClientMessageInteractor.sendInitClientMessage()
        }
    }

    private class ActionListeners : UsedeskActionListener {
        private val listeners = CopyOnWriteArraySet<UsedeskActionListener>()

        fun add(listener: UsedeskActionListener) {
            listeners.add(listener)
        }

        fun remove(listener: UsedeskActionListener) {
            listeners.remove(listener)
        }

        fun isNoListeners() = listeners.isEmpty()

        override fun onModel(
            model: Model,
            newMessages: List<UsedeskMessage>,
            updatedMessages: List<UsedeskMessage>,
            removedMessages: List<UsedeskMessage>
        ) {
            listeners.forEach {
                it.onModel(
                    model,
                    newMessages,
                    updatedMessages,
                    removedMessages
                )
            }
        }

        override fun onException(usedeskException: Exception) {
            listeners.forEach { it.onException(usedeskException) }
        }
    }

    companion object {
        private const val REPEAT_DELAY = 5000L
        private const val FIRST_MESSAGE_DELAY = 2000L
        private const val COMMENT_ID_QUERY = "ticket_comment_id"
    }
}

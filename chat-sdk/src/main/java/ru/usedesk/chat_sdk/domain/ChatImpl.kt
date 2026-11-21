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
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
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
import ru.usedesk.chat_sdk.data.repository.configuration.UserInfoRepository
import ru.usedesk.chat_sdk.data.repository.form.FormRepository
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

    private val modelFlow = MutableStateFlow(
        Model(clientToken = userInfoRepository.getConfiguration().clientToken.orEmpty())
    )

    private val actionListeners = ActionListeners()

    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var reconnectJob: Job? = null
    private val firstMessageMutex = Mutex()
    private val outboxMutex = Mutex()
    private var firstMessageGate: CompletableDeferred<Unit>? = CompletableDeferred(Unit)

    private var chatInited: ChatInited? = null
    private var offlineFormToChat = false

    private var initedNotSentMessages = listOf<UsedeskMessage>()

    private var previousMessagesLoadingJob: Job? = null

    private val fileUploadProgressListeners =
        ConcurrentHashMap<String, CopyOnWriteArraySet<IFileUploadProgressListener>>()

    init {
        ioScope.launch {
            userInfoRepository.clientTokenFlowNotNull.collect { clientToken ->
                modelFlow.update {
                    it.copy(clientToken = clientToken)
                }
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
        val old = modelFlow.getAndUpdate { model ->
            when (model.connectionState) {
                UsedeskConnectionState.DISCONNECTED -> model.copy(
                    connectionState = UsedeskConnectionState.RECONNECTING
                )
                else -> model
            }
        }
        if (old.connectionState == UsedeskConnectionState.DISCONNECTED) {
            reconnectJob?.cancel()
            launchConnect()
        }
    }

    private fun setModel(onUpdate: Model.() -> Model) = modelFlow.update { it.onUpdate() }

    private fun onMessageUpdate(message: UsedeskMessage) {
        if (message is UsedeskMessage.File && message.file.isVideo()) {
            thumbnailRepository.loadThumbnail(message)
        }
        setModel {
            copy(messages = messages.map {
                when {
                    it is UsedeskMessageOwner.Client &&
                            message is UsedeskMessageOwner.Client &&
                            it.localId == message.localId || it is UsedeskMessageOwner.Agent &&
                            message is UsedeskMessageOwner.Agent &&
                            it.id == message.id -> message
                    else -> it
                }
            })
        }
    }

    private fun onMessageRemove(message: UsedeskMessage) {
        setModel { copy(messages = messages.filter { it.id != message.id }) }
    }

    private fun onMessagesNew(
        old: List<UsedeskMessage> = listOf(),
        new: List<UsedeskMessage> = listOf()
    ) {
        (old + new).forEach {
            if (it is UsedeskMessage.File && it.file.isVideo()) {
                thumbnailRepository.loadThumbnail(it)
            }
        }
        setModel {
            copy(
                messages = old + messages + new,
                inited = true
            )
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
                queued.forEach { sendPrepared(it) }
            }
            is ToSend.File -> {
                val queued = outboxMutex.withLock {
                    cachedMessagesRepository.queueFile(file, getNextLocalId(localId)).also {
                        onMessagesNew(new = listOf(it.message as UsedeskMessage))
                    }
                }
                sendPrepared(queued)
            }
            is ToSend.Text -> {
                val message = this.text.trim()
                if (message.isNotEmpty()) {
                    val sendingMessage = createSendingMessage(message, getNextLocalId(localId))
                    onMessagesNew(new = listOf(sendingMessage))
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
        withFirstMessageLock {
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

    private suspend fun withFirstMessageLock(task: suspend () -> Boolean) {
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
        withFirstMessageLock {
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
                val form = formMap[message.id] ?: UsedeskForm(message.id)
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

    override fun saveForm(form: UsedeskForm) {
        setModel {
            copy(
                formMap = formMap.toMutableMap().apply {
                    this[form.id] = form
                }
            )
        }
        ioScope.launch {
            formRepository.saveForm(form)
        }
    }

    override fun send(form: UsedeskForm) {
        setModel {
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
                copy(
                    formMap = formMap.toMutableMap().apply {
                        this[form.id] = newForm
                    }
                )
            }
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
                is SocketSendResponse.Done -> onMessageUpdate(
                    agentMessage.copy(
                        rating = rating.copy(selectedId = ratingId)
                    )
                )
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
                    chatInited?.let { onChatInited(it) }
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
                val message = modelFlow.value.messages.firstOrNull { it.id == messageId }
                if (message !is UsedeskMessageOwner.Client ||
                    message.status != UsedeskMessageOwner.Client.Status.SEND_FAILED
                ) return@launch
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
            onMessageRemove(message as UsedeskMessage)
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
                    if (queued.isNotEmpty()) onMessagesNew(new = queued.map { it.message as UsedeskMessage })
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
                val response = apiRepository.loadPreviousMessages(
                    configuration,
                    oldestMessageId
                )
                when (response) {
                    is LoadPreviousMessageResponse.Done -> {
                        setModel {
                            copy(
                                previousPageIsLoading = false,
                                previousPageIsAvailable = response.messages.isNotEmpty()
                            )
                        }
                        break
                    }
                    is LoadPreviousMessageResponse.Error -> delay(REPEAT_DELAY)
                }
            }
        }
    }

    override fun loadPreviousMessagesPage() {
        val old = modelFlow.getAndUpdate { model ->
            when {
                model.messages.firstOrNull() == null -> model
                !model.previousPageIsLoading && model.previousPageIsAvailable ->
                    model.copy(previousPageIsLoading = true)
                else -> model
            }
        }
        val oldestMessageId = old.messages.firstOrNull()?.commentId()
        if (oldestMessageId != null &&
            !old.previousPageIsLoading &&
            old.previousPageIsAvailable
        ) {
            launchPreviousMessagesLoading(oldestMessageId)
        }
    }

    private fun UsedeskMessage.commentId(): String = when (this) {
        is UsedeskMessage.File -> file.content.toUri()
            .getQueryParameter(COMMENT_ID_QUERY)
            ?: id
        else -> id
    }

    override fun release() {
        ioScope.cancel()
        additionalFieldsInteractor.release()
        apiRepository.disconnect()
    }

    private suspend fun onChatInited(chatInited: ChatInited) {
        userInfoRepository.setClientToken(chatInited.token)

        cachedMessagesRepository.awaitDraftChanges()
        val (notSentMessages, needToResendMessages) = outboxMutex.withLock {
            val model = modelFlow.value
            val ids = model.messages.mapTo(hashSetOf(), UsedeskMessage::id)
            val unsent = cachedMessagesRepository.getNotSentMessages().filterIsInstance<UsedeskMessage>()
            onMessagesNew(new = (chatInited.messages + unsent).filter { it.id !in ids })
            unsent to model.messages.isNotEmpty()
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
            setModel { copy(connectionState = UsedeskConnectionState.CONNECTED) }
        }

        override fun onDisconnected() {
            reconnectJob?.cancel()
            previousMessagesLoadingJob?.cancel()
            previousMessagesLoadingJob = null
            reconnectJob = ioScope.launch {
                delay(REPEAT_DELAY)
                connect()
            }
            setModel {
                copy(connectionState = UsedeskConnectionState.DISCONNECTED)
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
            this@ChatImpl.chatInited = chatInited
            ioScope.launch {
                this@ChatImpl.onChatInited(chatInited)
            }
        }

        override fun onMessagesOldReceived(messages: List<UsedeskMessage>) {
            this@ChatImpl.onMessagesNew(old = messages)
        }

        override fun onMessagesNewReceived(messages: List<UsedeskMessage>) {
            this@ChatImpl.onMessagesNew(new = messages)
        }

        override fun onMessageUpdated(message: UsedeskMessage) {
            this@ChatImpl.onMessageUpdate(message)
        }

        override fun onOfflineForm(
            offlineFormSettings: UsedeskOfflineFormSettings,
            chatInited: ChatInited
        ) {
            this@ChatImpl.chatInited = chatInited
            this@ChatImpl.offlineFormToChat =
                offlineFormSettings.workType == WorkType.ALWAYS_ENABLED_CALLBACK_WITH_CHAT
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

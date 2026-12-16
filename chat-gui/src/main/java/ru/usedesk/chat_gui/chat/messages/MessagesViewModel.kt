
package ru.usedesk.chat_gui.chat.messages

import android.net.Uri
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import ru.usedesk.chat_sdk.UsedeskChatSdk
import ru.usedesk.chat_sdk.domain.UsedeskChat
import ru.usedesk.chat_sdk.entity.UsedeskActionListener
import ru.usedesk.chat_sdk.entity.UsedeskFileInfo
import ru.usedesk.chat_sdk.entity.UsedeskForm
import ru.usedesk.chat_sdk.entity.UsedeskForm.Field
import ru.usedesk.chat_sdk.entity.UsedeskMessage
import ru.usedesk.chat_sdk.entity.UsedeskMessageAgentAudio
import ru.usedesk.chat_sdk.entity.UsedeskMessageAgentText
import ru.usedesk.chat_sdk.entity.UsedeskMessageAgentText.Button
import ru.usedesk.chat_sdk.entity.UsedeskMessageAgentVideo
import ru.usedesk.chat_sdk.entity.UsedeskMessageDraft
import ru.usedesk.common_gui.UsedeskViewModel
import ru.usedesk.common_sdk.entity.UsedeskEvent
import java.util.Calendar
import javax.inject.Inject

internal class MessagesViewModel @Inject constructor(
    private val usedeskChat: UsedeskChat,
    private val messagesReducer: MessagesReducer
) : UsedeskViewModel<MessagesViewModel.State>(State()) {

    private val removedMedia = Channel<String>(Channel.BUFFERED)
    val removedMediaUrls = removedMedia.receiveAsFlow()

    private val actionListener: UsedeskActionListener = object : UsedeskActionListener {
        override fun onModel(
            model: UsedeskChat.Model,
            newMessages: List<UsedeskMessage>,
            updatedMessages: List<UsedeskMessage>,
            removedMessages: List<UsedeskMessage>
        ) {
            mainScope.launch {
                onEvent(Event.ChatModel(model))
                for (message in removedMessages) {
                    if (message is UsedeskMessageAgentAudio || message is UsedeskMessageAgentVideo) {
                        removedMedia.send(message.file.content)
                    }
                }
            }
        }
    }

    init {
        onEvent(Event.MessageDraft(usedeskChat.getMessageDraft()))

        usedeskChat.addActionListener(actionListener)
    }

    fun onEvent(event: Event) {
        setModel { messagesReducer.reduceModel(this, event) }
    }

    override fun onCleared() {
        super.onCleared()

        usedeskChat.removeActionListener(actionListener)

        UsedeskChatSdk.release(false)
    }

    sealed interface Event {
        class Init(val groupAgentMessages: Boolean) : Event
        class ChatModel(val model: UsedeskChat.Model) : Event
        class MessageDraft(val messageDraft: UsedeskMessageDraft) : Event
        class MessagesShowed(val messagesRange: IntRange) : Event
        class MessageChanged(val message: String) : Event

        class SendRating(
            val message: UsedeskMessageAgentText,
            val ratingId: String
        ) : Event

        class AttachFiles(val files: Set<UsedeskFileInfo>) : Event
        class DetachFile(val file: UsedeskFileInfo) : Event
        class SendAgain(val id: String) : Event
        class RemoveMessage(val id: String) : Event
        class ShowToBottomButton(val show: Boolean) : Event
        class ShowAttachmentPanel(val show: Boolean) : Event
        object SendDraft : Event
        class MessageButtonClick(val button: Button) : Event
        class FormApplyClick(val messageId: String) : Event
        class FormChanged(val messageId: String, val field: Field) : Event
        class FormListClicked(val messageId: String, val list: Field.List) : Event
    }

    data class State(
        val messages: List<UsedeskMessage> = listOf(),
        val formMap: Map<String, UsedeskForm> = mapOf(),
        val thumbnailMap: Map<String, Uri> = mapOf(),
        val agentMessages: List<ChatItem.Message.Agent> = listOf(),
        val messageDraft: UsedeskMessageDraft = UsedeskMessageDraft(),
        val formSelector: FormSelector? = null,
        val fabToBottom: Boolean = false,
        val chatItems: List<ChatItem> = listOf(),
        val messagesScroll: Long = 0L,
        val attachmentPanelVisible: Boolean = false,
        val agentMessageShowed: Int = 0,
        val hasPreviousMessages: Boolean = true,
        val groupAgentMessages: Boolean = false,
        val previousLoading: Boolean = false,
        val goToBottom: UsedeskEvent<Unit>? = null,
        val openUrl: UsedeskEvent<String>? = null,
        val lastChatModel: UsedeskChat.Model? = null
    )

    class FormSelector(
        val formId: String,
        val list: Field.List,
        val parentSelectedId: Long?
    )

    internal sealed interface ChatItem {
        sealed interface Message : ChatItem {
            val message: UsedeskMessage
            val isLastOfGroup: Boolean

            data class Client(
                override val message: UsedeskMessage,
                override val isLastOfGroup: Boolean
            ) : Message

            data class Agent(
                override val message: UsedeskMessage,
                override val isLastOfGroup: Boolean,
                val showName: Boolean,
                val showAvatar: Boolean
            ) : Message
        }

        class MessageAgentName(
            val name: String
        ) : ChatItem

        class ChatDate(
            val calendar: Calendar
        ) : ChatItem

        object Loading : ChatItem
    }
}

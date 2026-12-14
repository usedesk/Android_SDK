
package ru.usedesk.chat_sdk.entity

import ru.usedesk.chat_sdk.data.repository.api.loader.socket._entity.SocketResponse

internal data class ChatInited(
    val token: String,
    val waitingEmail: Boolean,
    val messages: List<SocketResponse.AddMessage.Message?>?,
    val offlineFormSettings: UsedeskOfflineFormSettings,
    val status: Int?,
    val clientId: Long?
)

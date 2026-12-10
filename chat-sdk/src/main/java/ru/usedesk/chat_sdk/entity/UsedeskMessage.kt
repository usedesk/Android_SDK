
package ru.usedesk.chat_sdk.entity

import java.util.Calendar

sealed interface UsedeskMessage {
    val id: String
    val createdAt: Calendar

    sealed interface Text : UsedeskMessage {
        val text: String
        val convertedText: String
    }

    sealed interface File : UsedeskMessage {
        val file: UsedeskFile
    }
}

internal var UsedeskMessage.operatorCommentId: String?
    get() = when (this) {
        is UsedeskMessageAgentText -> operatorCommentId
        is UsedeskMessage.File -> file.operatorCommentId
        else -> null
    }
    set(value) {
        when (this) {
            is UsedeskMessageAgentText -> operatorCommentId = value
            is UsedeskMessage.File -> file.operatorCommentId = value
            else -> Unit
        }
    }

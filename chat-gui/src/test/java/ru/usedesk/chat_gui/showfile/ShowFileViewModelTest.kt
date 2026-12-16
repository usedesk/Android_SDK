package ru.usedesk.chat_gui.showfile

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import ru.usedesk.chat_sdk.domain.UsedeskChat
import ru.usedesk.chat_sdk.entity.UsedeskFile
import ru.usedesk.chat_sdk.entity.UsedeskMessage
import ru.usedesk.chat_sdk.entity.UsedeskMessageAgentFile
import ru.usedesk.chat_sdk.entity.UsedeskMessageAgentImage
import ru.usedesk.chat_sdk.entity.UsedeskMessageClientFile
import ru.usedesk.chat_sdk.entity.UsedeskMessageOwner
import java.util.Calendar

class ShowFileViewModelTest {
    private val file = UsedeskFile("https://example.org/a.pdf", "application/pdf", "100", "a.pdf")
    private val opened = UsedeskMessageAgentFile("a", Calendar.getInstance(), file, "", "")
    private val viewer = ShowFileViewModel()

    private fun update(vararg messages: UsedeskMessage, removed: List<UsedeskMessage> = emptyList()) {
        viewer.onModel(UsedeskChat.Model(messages = messages.toList()), emptyList(), emptyList(), removed)
    }

    @Test
    fun deletingAnotherMessageWithTheSameFileKeepsPreviewOpen() {
        val other = opened.copy(id = "b", file = file.copy())
        viewer.setFile(file)
        update(other, opened)
        update(opened, removed = listOf(other))
        assertNull(viewer.modelFlow.value.close)

        update(removed = listOf(opened))
        val close = viewer.modelFlow.value.close
        assertNotNull(close)
        update(removed = listOf(opened))
        assertSame(close, viewer.modelFlow.value.close)
    }

    @Test
    fun removedFileCannotBeDownloadedAgainWhenTheViewIsRecreated() {
        viewer.setFile(file)
        update(opened)
        update(removed = listOf(opened))
        assertNull(viewer.modelFlow.value.file)
        viewer.setFile(file.copy())
        viewer.onRetryPreview()
        viewer.onLoaded(true)
        assertNull(viewer.modelFlow.value.file)
        assertNotNull(viewer.modelFlow.value.close)
    }

    @Test
    fun restoredFileClosesAfterHistoryReload() {
        viewer.setFile(file.copy())
        update(opened)
        update(removed = listOf(opened.copy(file = file.copy())))
        assertNotNull(viewer.modelFlow.value.close)
    }

    @Test
    fun imagesFromOneMessageAreDistinguishedByUrl() {
        val photo = file.copy(content = "a.png", type = "image/png")
        val first = UsedeskMessageAgentImage("comment", opened.createdAt, photo, "", "")
        val second = first.copy(file = photo.copy(content = "b.png"))
        viewer.setFile(photo)
        update(first, second)
        update(first, removed = listOf(second))
        assertNull(viewer.modelFlow.value.close)
        update(removed = listOf(first))
        assertNotNull(viewer.modelFlow.value.close)
    }

    @Test
    fun agentDeletionDoesNotCloseClientFile() {
        val client = UsedeskMessageClientFile(opened.id, opened.createdAt, file,
            UsedeskMessageOwner.Client.Status.SUCCESSFULLY_SENT)
        val agent = opened.copy(file = file.copy())
        viewer.setFile(file)
        update(agent, client)
        update(client, removed = listOf(agent))
        assertNull(viewer.modelFlow.value.close)
    }
}

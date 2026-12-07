package com.mosaedi.assistant

enum class AssistantState { IDLE, LISTENING, THINKING, SPEAKING, ERROR }

data class ChatMessage(
    val id: Long,
    val conversationId: Long,
    val role: String,
    val content: String,
    /** true إذا كان الرد منفّذًا محليًا (وقت/تاريخ/بطارية/تحية) وليس من الذكاء الاصطناعي. */
    val isLocal: Boolean,
    val createdAt: Long
) {
    val isUser: Boolean get() = role == ROLE_USER

    companion object {
        const val ROLE_USER = "user"
        const val ROLE_ASSISTANT = "assistant"
    }
}

data class Conversation(val id: Long, val title: String, val updatedAt: Long)

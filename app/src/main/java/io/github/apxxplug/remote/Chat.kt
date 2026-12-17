package io.github.apxxplug.remote

/** A chat line. [from] = controller id, "" = the owner. [event] = [JOIN] or [LEAVE]: a muted system line, no text. */
class ChatLine(val from: String, val name: String, val text: String, val mine: Boolean, val event: String? = null) {
    companion object {
        const val JOIN = "join"
        const val LEAVE = "leave"
    }
}

/** Chat of the current room, in memory only: nothing is kept, it is gone with the app. */
class Chat {
    val lines = ArrayDeque<ChatLine>()
    /** Text lines ever added, for unread counts (old lines drop off [lines]); join and leave lines do not count. */
    var total = 0; private set
    /** [total] when the chat was last open: kept here, so a new screen or rotation keeps the unread count. */
    var seen = 0
    fun add(l: ChatLine) { lines.addLast(l); if (l.event == null) total++; if (lines.size > 200) lines.removeFirst() }
    /** A new room: no lines and nothing unread. */
    fun clear() { lines.clear(); total = 0; seen = 0 }
}

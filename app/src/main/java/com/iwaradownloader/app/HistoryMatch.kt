package com.iwaradownloader.app

/**
 * Decides whether a history line is the same download as the one being requested.
 * Posts are compared by kind and id, so iwara.ai, "www.", title slugs etc. don't matter.
 */
object HistoryMatch {

    private val OTHER_FORMATS = setOf("gif", "mp3", "image")

    /** Same format, or two video qualities where either one is "best". */
    private fun sameFormat(logged: String, wanted: String): Boolean {
        val a = logged.lowercase()
        val b = wanted.lowercase()
        if (a == b) return true
        if (a in OTHER_FORMATS || b in OTHER_FORMATS) return false
        return a == "best" || b == "best"
    }

    fun matches(line: String, url: String, identifier: String): Boolean {
        val entry = line.trim().removePrefix("\uFEFF")
        val wanted = Utils.parse(url) ?: return false
        val hasFormat = '|' in entry
        if (Utils.parse(entry.substringBeforeLast('|')) != wanted) return false
        // a bare URL with no format counts as downloaded
        return !hasFormat || sameFormat(entry.substringAfterLast('|').trim(), identifier)
    }
}

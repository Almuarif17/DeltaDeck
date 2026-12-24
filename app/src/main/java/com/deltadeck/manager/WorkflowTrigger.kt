package com.deltadeck.manager

private val COMMENT = Regex("""(^|\s)#.*""")
private val ON_KEY = Regex("""^["']?on["']?\s*:(\s|$)""")

/**
 * Whether a workflow file can be started by hand, that is, its "on" part names workflow_dispatch.
 * Only that part is read, so comments, conditions and scripts that mention the word don't count.
 * This is not a full YAML parser: whatever it doesn't understand counts as no.
 */
fun hasManualTrigger(yaml: String): Boolean {
    val lines = yaml.lines().map { it.replace(COMMENT, "") }.filter { it.isNotBlank() }
    val start = lines.indexOfFirst { ON_KEY.containsMatchIn(it) }
    if (start < 0) return false
    val value = lines[start].substringAfter(':').trim()
    // Runs until the next top-level key. List items and closing brackets may sit at the left edge.
    val block = lines.drop(start + 1).takeWhile { it.first() in " -]}" }
    val flow = (listOf(value) + block).joinToString(" ").trim()
    val events = when {
        flow.startsWith("[") || flow.startsWith("{") -> flowEntries(flow)
        value.isNotEmpty() -> listOf(value)
        // Deeper lines are settings of an event, not events.
        else -> block.filter { it.indent() == block.first().indent() }
    }
    return events.any {
        it.trim().removePrefix("- ").substringBefore(':').trim().trim('"', '\'') == "workflow_dispatch"
    }
}

private fun String.indent(): Int = indexOfFirst { it != ' ' }

/** The outermost entries of [a, b] or {a: ..., b: ...}, without anything nested inside them. */
private fun flowEntries(flow: String): List<String> {
    val entries = mutableListOf(StringBuilder())
    var depth = 0
    for (c in flow) {
        when {
            c in "[{" -> depth++
            c in "]}" -> if (--depth == 0) break
            depth > 1 -> Unit
            c == ',' -> entries += StringBuilder()
            else -> entries.last().append(c)
        }
    }
    return entries.map { it.toString() }
}

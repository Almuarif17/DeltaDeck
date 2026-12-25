package com.deltadeck.manager

private val COMMENT = Regex("""(^|\s)#.*""")
private val ON_KEY = Regex("""^["']?on["']?\s*:(\s|$)""")

/** The kinds of input that GitHub's workflow_dispatch form supports. */
enum class WorkflowInputType { STRING, CHOICE, BOOLEAN, NUMBER, ENVIRONMENT }

/** One input declared by a workflow_dispatch trigger. */
data class WorkflowInput(
    val name: String,
    val description: String? = null,
    val required: Boolean = false,
    val default: String? = null,
    val type: WorkflowInputType = WorkflowInputType.STRING,
    val options: List<String> = emptyList(),
) {
    /** The value shown when the confirmation form opens. */
    fun initialValue(): String = when (type) {
        WorkflowInputType.BOOLEAN -> (default?.equals("true", ignoreCase = true) == true).toString()
        WorkflowInputType.CHOICE -> default?.takeIf { it.isNotEmpty() }
            ?: options.firstOrNull().orEmpty()
        else -> default.orEmpty()
    }
}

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

/**
 * Reads the optional inputs of workflow_dispatch without adding a YAML dependency.
 * A malformed inputs block means no form fields, just as in Step 2f; trigger detection is separate.
 */
fun parseWorkflowInputs(yaml: String): List<WorkflowInput> {
    return try {
        val lines = inputYamlLines(yaml)
        val dispatch = findDispatch(lines) ?: return emptyList()
        inputsFromDispatch(dispatch) ?: emptyList()
    } catch (_: Exception) {
        emptyList()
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

// The input parser uses a small YAML subset: indentation-based maps and lists, plus flow maps
// and lists. It deliberately does not evaluate anchors, tags, or multiline scalar values.
private data class InputYamlLine(val indent: Int, val text: String)
private data class InputYamlEntry(
    val key: String,
    val value: String,
    val children: List<InputYamlLine>,
)

private fun inputYamlLines(yaml: String): List<InputYamlLine> = yaml.lines().mapNotNull { raw ->
    val line = stripYamlComment(raw)
    if (line.isBlank()) return@mapNotNull null
    val indent = line.indexOfFirst { it != ' ' }.let { if (it < 0) line.length else it }
    InputYamlLine(indent, line.substring(indent).trimEnd())
}

/** Removes a comment only when # starts a YAML comment, not inside a quoted scalar. */
private fun stripYamlComment(line: String): String {
    var quote: Char? = null
    var escaped = false
    var index = 0
    while (index < line.length) {
        val c = line[index]
        if (escaped) {
            escaped = false
            index++
            continue
        }
        if (quote == '"' && c == '\\') {
            escaped = true
            index++
            continue
        }
        if (quote != null) {
            if (c == quote) {
                if (quote == '\'' && index + 1 < line.length && line[index + 1] == '\'') {
                    index += 2
                    continue
                }
                quote = null
            }
            index++
            continue
        }
        when (c) {
            '"', '\'' -> quote = c
            '#' -> if (index == 0 || line[index - 1].isWhitespace()) return line.substring(0, index)
        }
        index++
    }
    return line
}

/** Splits a key: value pair at the first colon outside quotes and nested flow collections. */
private fun inputKeyValue(text: String): Pair<String, String>? {
    var quote: Char? = null
    var escaped = false
    var depth = 0
    for (index in text.indices) {
        val c = text[index]
        if (escaped) {
            escaped = false
            continue
        }
        if (quote == '"' && c == '\\') {
            escaped = true
            continue
        }
        if (quote != null) {
            if (c == quote) {
                if (quote == '\'' && index + 1 < text.length && text[index + 1] == '\'') continue
                quote = null
            }
            continue
        }
        when (c) {
            '"', '\'' -> quote = c
            '{', '[' -> depth++
            '}', ']' -> if (depth > 0) depth--
            ':' -> if (depth == 0) {
                val key = inputKey(text.substring(0, index).trim())
                if (key.isEmpty()) return null
                return key to text.substring(index + 1).trim()
            }
        }
    }
    return null
}

private fun inputKey(text: String): String =
    if (text.startsWith("\"") || text.startsWith("'")) inputScalar(text) ?: text else text

/** Parses a flow mapping, retaining each value in its original form for the next parsing step. */
private fun inputFlowMap(text: String): List<InputYamlEntry>? {
    val value = text.trim()
    if (value.length < 2 || value.first() != '{' || value.last() != '}') return null
    val inside = value.substring(1, value.lastIndex)
    if (inside.isBlank()) return emptyList()
    val parts = splitInputFlow(inside) ?: return null
    val result = mutableListOf<InputYamlEntry>()
    for (part in parts) {
        if (part.isBlank()) continue
        val pair = inputKeyValue(part) ?: return null
        result += InputYamlEntry(pair.first, pair.second, emptyList())
    }
    return result
}

/** Parses a flow sequence of scalar options. */
private fun inputFlowList(text: String): List<String>? {
    val value = text.trim()
    if (value.length < 2 || value.first() != '[' || value.last() != ']') return null
    val inside = value.substring(1, value.lastIndex)
    if (inside.isBlank()) return emptyList()
    val parts = splitInputFlow(inside) ?: return null
    val result = mutableListOf<String>()
    for (part in parts) {
        if (part.isBlank()) continue
        result += inputScalar(part) ?: return null
    }
    return result
}

/** Splits on commas at the outermost flow level, respecting quotes and nested collections. */
private fun splitInputFlow(text: String): List<String>? {
    val result = mutableListOf<String>()
    var start = 0
    var depth = 0
    var quote: Char? = null
    var escaped = false
    var index = 0
    while (index < text.length) {
        val c = text[index]
        if (escaped) {
            escaped = false
            index++
            continue
        }
        if (quote == '"' && c == '\\') {
            escaped = true
            index++
            continue
        }
        if (quote != null) {
            if (c == quote) {
                if (quote == '\'' && index + 1 < text.length && text[index + 1] == '\'') {
                    index += 2
                    continue
                }
                quote = null
            }
            index++
            continue
        }
        when (c) {
            '"', '\'' -> quote = c
            '{', '[' -> depth++
            '}', ']' -> {
                depth--
                if (depth < 0) return null
            }
            ',' -> if (depth == 0) {
                result += text.substring(start, index)
                start = index + 1
            }
        }
        index++
    }
    if (quote != null || escaped || depth != 0) return null
    result += text.substring(start)
    return result
}

/** Reads a mapping at one indentation level and keeps each value's nested lines. */
private fun inputBlockMap(
    lines: List<InputYamlLine>,
    start: Int,
    end: Int,
    indent: Int,
): List<InputYamlEntry>? {
    if (start >= end) return emptyList()
    val result = mutableListOf<InputYamlEntry>()
    var index = start
    while (index < end) {
        val line = lines[index]
        if (line.indent < indent) break
        if (line.indent > indent) return null
        val pair = inputKeyValue(line.text) ?: return null
        var next = index + 1
        while (next < end && lines[next].indent > indent) next++
        if (next > index + 1 && pair.second.isNotEmpty()) return null
        val children = if (pair.second.isEmpty() && next > index + 1) {
            lines.subList(index + 1, next)
        } else {
            emptyList()
        }
        result += InputYamlEntry(pair.first, pair.second, children)
        index = next
    }
    return result
}

private fun inputBlockList(lines: List<InputYamlLine>): List<String>? {
    if (lines.isEmpty()) return emptyList()
    val indent = lines.first().indent
    val result = mutableListOf<String>()
    for (line in lines) {
        if (line.indent != indent || !line.text.startsWith("-")) return null
        val value = line.text.substring(1).trim()
        if (value.isEmpty()) return null
        result += inputScalar(value) ?: return null
    }
    return result
}

/** Finds workflow_dispatch in the on mapping, including an inline on: {...} mapping. */
private fun findDispatch(lines: List<InputYamlLine>): InputYamlEntry? {
    val onIndex = lines.indexOfFirst {
        it.indent == 0 && inputKeyValue(it.text)?.first == "on"
    }
    if (onIndex < 0) return null
    val onLine = lines[onIndex]
    val onValue = inputKeyValue(onLine.text)?.second.orEmpty()
    var end = onIndex + 1
    while (end < lines.size && lines[end].indent > onLine.indent) end++
    val entries = when {
        onValue.isEmpty() -> {
            if (end == onIndex + 1) return null
            inputBlockMap(lines, onIndex + 1, end, lines[onIndex + 1].indent) ?: return null
        }
        onValue.startsWith("{") -> inputFlowMap(onValue) ?: return null
        else -> return null
    }
    return entries.firstOrNull { it.key == "workflow_dispatch" }
}

private fun inputsFromDispatch(dispatch: InputYamlEntry): List<WorkflowInput>? {
    val entries = when {
        dispatch.value.isEmpty() -> {
            if (dispatch.children.isEmpty()) return emptyList()
            inputBlockMap(
                dispatch.children,
                0,
                dispatch.children.size,
                dispatch.children.first().indent,
            ) ?: return null
        }
        dispatch.value.startsWith("{") -> inputFlowMap(dispatch.value) ?: return null
        else -> return emptyList()
    }
    val inputs = entries.firstOrNull { it.key == "inputs" } ?: return emptyList()
    return inputsFromEntry(inputs)
}

private fun inputsFromEntry(inputs: InputYamlEntry): List<WorkflowInput>? {
    val entries = when {
        inputs.value.isEmpty() -> {
            if (inputs.children.isEmpty()) return emptyList()
            inputBlockMap(inputs.children, 0, inputs.children.size, inputs.children.first().indent)
                ?: return null
        }
        inputs.value.startsWith("{") -> inputFlowMap(inputs.value) ?: return null
        inputs.value.equals("null", ignoreCase = true) || inputs.value == "~" -> return emptyList()
        else -> return null
    }
    val result = mutableListOf<WorkflowInput>()
    for (entry in entries) {
        result += inputDefinition(entry) ?: return null
    }
    return result
}

private fun inputDefinition(entry: InputYamlEntry): WorkflowInput? {
    val fields = when {
        entry.value.isEmpty() -> {
            if (entry.children.isEmpty()) emptyList()
            else inputBlockMap(entry.children, 0, entry.children.size, entry.children.first().indent)
                ?: return null
        }
        entry.value.startsWith("{") -> inputFlowMap(entry.value) ?: return null
        entry.value.equals("null", ignoreCase = true) || entry.value == "~" -> emptyList()
        else -> return null
    }
    val byName = fields.associateBy { it.key }
    val description = byName["description"]?.let(::inputScalarField)
    val required = when (byName["required"]?.let(::inputScalarField)?.lowercase()) {
        null, "false" -> false
        "true" -> true
        else -> return null
    }
    val default = byName["default"]?.let(::inputScalarField)
    val type = when (byName["type"]?.let(::inputScalarField)?.lowercase()) {
        null, "string" -> WorkflowInputType.STRING
        "choice" -> WorkflowInputType.CHOICE
        "boolean" -> WorkflowInputType.BOOLEAN
        "number" -> WorkflowInputType.NUMBER
        "environment" -> WorkflowInputType.ENVIRONMENT
        else -> return null
    }
    val optionsEntry = byName["options"]
    val options = when {
        optionsEntry == null -> emptyList()
        optionsEntry.value.isNotEmpty() -> inputFlowList(optionsEntry.value) ?: return null
        optionsEntry.children.isNotEmpty() -> inputBlockList(optionsEntry.children) ?: return null
        else -> emptyList()
    }
    return WorkflowInput(
        name = entry.key,
        description = description,
        required = required,
        default = default,
        type = type,
        options = options,
    )
}

private fun inputScalarField(entry: InputYamlEntry): String? {
    if (entry.children.isNotEmpty()) throw IllegalArgumentException("Nested scalar")
    return inputScalar(entry.value)
}

/** Reads a quoted or unquoted scalar; null and ~ mean that no value was supplied. */
private fun inputScalar(text: String): String? {
    val value = text.trim()
    if (value.isEmpty() || value == "~" || value.equals("null", ignoreCase = true)) return null
    if (value.first() == '"' || value.first() == '\'') return inputQuotedScalar(value)
    if (value.first() == '[' || value.first() == '{') {
        throw IllegalArgumentException("Not a scalar")
    }
    return value
}

private fun inputQuotedScalar(value: String): String {
    val quote = value.first()
    val result = StringBuilder()
    var index = 1
    while (index < value.length) {
        val c = value[index]
        if (quote == '"' && c == '\\') {
            if (++index >= value.length) throw IllegalArgumentException("Bad escape")
            when (val escaped = value[index]) {
                'n' -> result.append('\n')
                'r' -> result.append('\r')
                't' -> result.append('\t')
                '0' -> result.append('\u0000')
                'u' -> {
                    if (index + 4 >= value.length) throw IllegalArgumentException("Bad unicode")
                    val hex = value.substring(index + 1, index + 5)
                    result.append(hex.toInt(16).toChar())
                    index += 4
                }
                else -> result.append(escaped)
            }
            index++
            continue
        }
        if (c == quote) {
            if (quote == '\'' && index + 1 < value.length && value[index + 1] == '\'') {
                result.append('\'')
                index += 2
                continue
            }
            if (value.substring(index + 1).isNotBlank()) {
                throw IllegalArgumentException("Text after scalar")
            }
            return result.toString()
        }
        result.append(c)
        index++
    }
    throw IllegalArgumentException("Unclosed quote")
}

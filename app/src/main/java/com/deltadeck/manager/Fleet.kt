package com.deltadeck.manager

private val fleetEntryPattern = Regex("^[\\w.-]+/[\\w.-]+$")

/**
 * Reads the deliberately small fleet.yml subset: a optional repos: header and dash items.
 * Invalid lines are ignored, duplicates keep their first position, and at most 50 are returned.
 */
fun parseFleet(yaml: String): List<String> {
    val entries = mutableListOf<String>()
    val seen = mutableSetOf<String>()
    for (rawLine in yaml.lines()) {
        // A # starts a YAML comment only at the beginning or after whitespace.
        val comment = rawLine.indices.firstOrNull {
            rawLine[it] == '#' && (it == 0 || rawLine[it - 1].isWhitespace())
        }
        val line = (if (comment == null) rawLine else rawLine.substring(0, comment)).trim()
        if (line.isEmpty() || line == "repos:") continue
        if (!line.startsWith('-') || line.getOrNull(1)?.isWhitespace() != true) continue
        var entry = line.substring(1).trim()
        if (entry.length >= 2 &&
            ((entry.first() == '"' && entry.last() == '"') ||
                (entry.first() == '\'' && entry.last() == '\''))
        ) {
            entry = entry.substring(1, entry.lastIndex).trim()
        }
        if (!fleetEntryPattern.matches(entry) || !seen.add(entry)) continue
        entries += entry
        if (entries.size == 50) break
    }
    return entries
}

/** Puts API repos named by the fleet first, then leaves every other API repo in its old order. */
fun orderReposByFleet(repos: List<GitHubRepo>, fleet: List<String>?): List<GitHubRepo> {
    if (fleet.isNullOrEmpty()) return repos
    val remaining = repos.toMutableList()
    val ordered = mutableListOf<GitHubRepo>()
    for (fullName in fleet) {
        val index = remaining.indexOfFirst { it.fullName == fullName }
        if (index >= 0) ordered += remaining.removeAt(index)
    }
    if (ordered.isEmpty()) return repos
    return ordered + remaining
}

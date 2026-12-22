package com.example.zip

import com.example.model.ProjectFile
import java.nio.charset.StandardCharsets

data class WorkflowPatchResult(
    val file: ProjectFile,
    val wasPatched: Boolean,
    val summary: String
)

object WorkflowPatcher {

    private const val TARGET_BRANCH_GLOB = "zip2apk/**"
    private const val TARGET_BRANCH_EXACT = "zip2apk/build"

    private val PARALLEL_FLAG_REGEX = Regex("(?<=\\s|^)--parallel(?=\\s|$)")
    private val BUILD_CACHE_FLAG_REGEX = Regex("(?<=\\s|^)--build-cache(?=\\s|$)")
    private val EXCLUDE_LINT_REGEX = Regex("(?<=\\s|^)(?:-x|--exclude-task)\\s+['\"]?(?::?\\S*:)?lint\\S*['\"]?(?=\\s|$)")
    private val EXCLUDE_TEST_REGEX = Regex("(?<=\\s|^)(?:-x|--exclude-task)\\s+['\"]?(?::?\\S*:)?test\\S*['\"]?(?=\\s|$)")
    private val GRADLE_ASSEMBLE_REGEX = Regex("^(.*?\\b(?:\\./)?gradle(?:w(?:\\.bat)?)?\\s+.*?\\bassemble\\S*.*?)(?=\\s*(?:&&|\\|\\||;|\\||\\\\|#|$))(.*)$", RegexOption.IGNORE_CASE)

    fun isWorkflowFile(relativePath: String): Boolean {
        val lower = relativePath.lowercase()
        return lower.startsWith(".github/workflows/") &&
            (lower.endsWith(".yml") || lower.endsWith(".yaml"))
    }

    fun patchWorkflow(file: ProjectFile): WorkflowPatchResult {
        val raw = file.bytes.toString(StandardCharsets.UTF_8)
        val lineEnding = if (raw.contains("\r\n")) "\r\n" else "\n"
        val normalized = raw.replace("\r\n", "\n").replace("\r", "\n")
        val hadTrailingNewline = normalized.endsWith("\n")
        val lines = normalized.split("\n").toMutableList()
        if (hadTrailingNewline && lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }

        val changes = mutableListOf<String>()

        // (a) & (b): Patch top-level `on:` trigger block
        patchOnBlock(lines, changes)

        // (c): Append speed flags to Gradle assemble commands without duplicating
        if (patchGradleAssembleFlags(lines)) {
            changes.add("added Gradle speed flags (--parallel --build-cache -x lint -x test)")
        }

        // (d): Add compression-level: 0 to actions/upload-artifact@v4 steps uploading .apk
        if (patchUploadArtifactCompression(lines)) {
            changes.add("set compression-level: 0 for APK upload-artifact@v4")
        }

        if (changes.isEmpty()) {
            return WorkflowPatchResult(file, false, "Already optimized & compatible")
        }

        val patchedText = buildString {
            append(lines.joinToString(lineEnding))
            if (hadTrailingNewline) append(lineEnding)
        }
        return WorkflowPatchResult(
            file = file.copy(bytes = patchedText.toByteArray(StandardCharsets.UTF_8)),
            wasPatched = true,
            summary = changes.joinToString("; ")
        )
    }

    private fun patchOnBlock(lines: MutableList<String>, changes: MutableList<String>) {
        val onIndex = lines.indexOfFirst { line ->
            val trimmed = line.trimStart()
            indentOf(line) == 0 && (
                trimmed.startsWith("on:") ||
                    trimmed.startsWith("\"on\":") ||
                    trimmed.startsWith("'on':")
                ) && isValidKeyAfterColon(trimmed, trimmed.indexOf(':'))
        }
        if (onIndex == -1) return

        val onValueAfterColon = stripInlineComment(lines[onIndex].substringAfter(':')).trim()
        if (onValueAfterColon.isNotEmpty()) return

        var onEnd = findBlockEnd(lines, onIndex, parentIndent = 0)
        val onChildIndent = findFirstChildKeyIndent(lines, onIndex + 1, onEnd, parentIndent = 0)
            ?: return

        val pushIndex = (onIndex + 1 until onEnd).firstOrNull { i ->
            val line = lines[i]
            val trimmed = line.trimStart()
            indentOf(line) == onChildIndent && trimmed.startsWith("push:") &&
                isValidKeyAfterColon(trimmed, 4)
        } ?: return

        var pushEnd = findBlockEnd(lines, pushIndex, parentIndent = onChildIndent)

        // (b) Move mis-indented `workflow_dispatch:` out from inside `push:`
        val misplacedDispatchIndex = (pushIndex + 1 until pushEnd).firstOrNull { i ->
            val line = lines[i]
            val trimmed = line.trimStart()
            !isBlankOrComment(line) &&
                indentOf(line) > onChildIndent &&
                trimmed.startsWith("workflow_dispatch:") &&
                isValidKeyAfterColon(trimmed, "workflow_dispatch".length)
        }

        if (misplacedDispatchIndex != null) {
            val misplacedIndent = indentOf(lines[misplacedDispatchIndex])
            val dispatchEnd = findBlockEnd(lines, misplacedDispatchIndex, misplacedIndent)
            val delta = misplacedIndent - onChildIndent
            val movedLines = lines.subList(misplacedDispatchIndex, dispatchEnd).map { l ->
                if (l.isBlank()) "" else {
                    val newIndent = maxOf(onChildIndent, indentOf(l) - delta)
                    " ".repeat(newIndent) + l.trimStart()
                }
            }
            for (r in dispatchEnd - 1 downTo misplacedDispatchIndex) {
                lines.removeAt(r)
            }
            onEnd = findBlockEnd(lines, onIndex, parentIndent = 0)
            lines.addAll(onEnd, movedLines)
            pushEnd = findBlockEnd(lines, pushIndex, parentIndent = onChildIndent)
            changes.add("fixed misplaced workflow_dispatch indentation")
        }

        // (a) Ensure push.branches includes 'zip2apk/**' if branches filter exists
        val pushLineAfterColon = stripInlineComment(lines[pushIndex].substringAfter(':')).trim()
        if (pushLineAfterColon.isEmpty()) {
            val pushChildIndent = findFirstChildKeyIndent(lines, pushIndex + 1, pushEnd, onChildIndent)
            if (pushChildIndent != null) {
                val branchesIndex = (pushIndex + 1 until pushEnd).firstOrNull { i ->
                    val line = lines[i]
                    val trimmed = line.trimStart()
                    indentOf(line) == pushChildIndent &&
                        trimmed.startsWith("branches:") &&
                        isValidKeyAfterColon(trimmed, "branches".length)
                }

                if (branchesIndex != null) {
                    val rawLine = lines[branchesIndex]
                    val colonPos = rawLine.indexOf(':')
                    val prefix = rawLine.substring(0, colonPos + 1)
                    val afterColon = rawLine.substring(colonPos + 1)
                    val commentPart = extractInlineComment(afterColon)
                    val valuePart = stripInlineComment(afterColon).trim()

                    if (valuePart.startsWith("[") && valuePart.endsWith("]")) {
                        val inner = valuePart.substring(1, valuePart.length - 1)
                        val items = inner.split(',')
                            .map { it.trim().removeSurrounding("'").removeSurrounding("\"") }
                            .filter { it.isNotEmpty() }

                        if (!alreadyMatchesZip2Apk(items)) {
                            val trimmedInner = inner.trim()
                            val newInner = if (trimmedInner.isEmpty()) {
                                "'$TARGET_BRANCH_GLOB'"
                            } else {
                                "$trimmedInner, '$TARGET_BRANCH_GLOB'"
                            }
                            lines[branchesIndex] = "$prefix [ $newInner ]$commentPart"
                            changes.add("added '$TARGET_BRANCH_GLOB' to inline branches list")
                        }
                    } else if (valuePart.isEmpty()) {
                        val branchesEnd = findBlockEnd(lines, branchesIndex, pushChildIndent)
                        val items = mutableListOf<String>()
                        var lastItemIndex = -1
                        var itemIndent = pushChildIndent + 2

                        for (i in branchesIndex + 1 until branchesEnd) {
                            val l = lines[i]
                            val t = l.trimStart()
                            if (t.startsWith("- ") || t == "-") {
                                itemIndent = indentOf(l)
                                lastItemIndex = i
                                val itemVal = stripInlineComment(t.removePrefix("-")).trim()
                                    .removeSurrounding("'")
                                    .removeSurrounding("\"")
                                if (itemVal.isNotEmpty()) {
                                    items.add(itemVal)
                                }
                            }
                        }

                        if (lastItemIndex != -1 && !alreadyMatchesZip2Apk(items)) {
                            lines.add(lastItemIndex + 1, " ".repeat(itemIndent) + "- '$TARGET_BRANCH_GLOB'")
                            changes.add("added '$TARGET_BRANCH_GLOB' to multi-line branches list")
                        }
                    }
                }
            }
        }
    }

    private fun patchGradleAssembleFlags(lines: MutableList<String>): Boolean {
        var modified = false
        for (i in lines.indices) {
            val line = lines[i]
            val trimmed = line.trimStart()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("echo ")) continue
            // Skip plain gradle version/wrapper setup lines without assemble
            if (!trimmed.contains("gradlew", ignoreCase = true) && !trimmed.contains("gradle ", ignoreCase = true)) {
                continue
            }
            if (!trimmed.contains("assemble", ignoreCase = true)) continue
            // Avoid touching multi-line continued commands unless on the actual final line
            val withoutTrailingComment = stripInlineComment(line)
            if (withoutTrailingComment.trimEnd().endsWith("\\")) continue

            val match = GRADLE_ASSEMBLE_REGEX.matchEntire(line) ?: continue
            val commandPart = match.groupValues[1]
            val restPart = match.groupValues[2]

            val missingFlags = mutableListOf<String>()
            if (!PARALLEL_FLAG_REGEX.containsMatchIn(commandPart)) missingFlags.add("--parallel")
            if (!BUILD_CACHE_FLAG_REGEX.containsMatchIn(commandPart)) missingFlags.add("--build-cache")
            if (!EXCLUDE_LINT_REGEX.containsMatchIn(commandPart)) missingFlags.add("-x lint")
            if (!EXCLUDE_TEST_REGEX.containsMatchIn(commandPart)) missingFlags.add("-x test")

            if (missingFlags.isNotEmpty()) {
                val spacer = if (commandPart.endsWith(" ")) "" else " "
                val restSpacer = if (restPart.isNotEmpty() && !restPart.startsWith(" ") && !restPart.startsWith(";") && !restPart.startsWith(")")) " " else ""
                lines[i] = "$commandPart$spacer${missingFlags.joinToString(" ")}$restSpacer$restPart"
                modified = true
            }
        }
        return modified
    }

    private fun patchUploadArtifactCompression(lines: MutableList<String>): Boolean {
        var modified = false
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()
            if (trimmed.contains("actions/upload-artifact@v4")) {
                // Find enclosing step boundaries (starts with `- ` at step indent <= uses indent)
                val stepStart = findEnclosingStepStart(lines, i)
                val stepListIndent = indentOf(lines[stepStart])
                val stepEnd = findStepEnd(lines, stepStart, stepListIndent)

                val stepText = lines.subList(stepStart, stepEnd).joinToString("\n").lowercase()
                val uploadsApk = stepText.contains(".apk")
                val hasCompression = (stepStart until stepEnd).any { idx ->
                    val t = lines[idx].trimStart()
                    t.startsWith("compression-level:") && isValidKeyAfterColon(t, "compression-level".length)
                }

                if (uploadsApk && !hasCompression) {
                    val withIndex = (stepStart until stepEnd).firstOrNull { idx ->
                        val t = lines[idx].trimStart()
                        t.startsWith("with:") && isValidKeyAfterColon(t, 4)
                    }
                    if (withIndex != null) {
                        val withIndent = indentOf(lines[withIndex])
                        val withEnd = findBlockEnd(lines, withIndex, withIndent)
                        val childIndent = findFirstChildKeyIndent(lines, withIndex + 1, withEnd, withIndent)
                            ?: (withIndent + 2)
                        lines.add(withEnd, " ".repeat(childIndent) + "compression-level: 0")
                        modified = true
                        i = withEnd + 1
                        continue
                    }
                }
            }
            i++
        }
        return modified
    }

    private fun findEnclosingStepStart(lines: List<String>, lineIndex: Int): Int {
        val currentIndent = indentOf(lines[lineIndex])
        for (i in lineIndex downTo 0) {
            val l = lines[i]
            val t = l.trimStart()
            if (!isBlankOrComment(l) && t.startsWith("- ") && indentOf(l) <= currentIndent) {
                return i
            }
        }
        return lineIndex
    }

    private fun findStepEnd(lines: List<String>, stepStart: Int, stepListIndent: Int): Int {
        var i = stepStart + 1
        while (i < lines.size) {
            val l = lines[i]
            if (!isBlankOrComment(l)) {
                val ind = indentOf(l)
                val t = l.trimStart()
                if (ind < stepListIndent || (ind == stepListIndent && t.startsWith("- "))) {
                    return i
                }
            }
            i++
        }
        return lines.size
    }

    private fun alreadyMatchesZip2Apk(branches: List<String>): Boolean {
        return branches.any { b ->
            val trimmed = b.trim()
            trimmed == "**" ||
                trimmed == TARGET_BRANCH_GLOB ||
                trimmed == "zip2apk/*" ||
                trimmed == TARGET_BRANCH_EXACT
        }
    }

    private fun indentOf(line: String): Int {
        var count = 0
        for (ch in line) {
            if (ch == ' ') count++
            else if (ch == '\t') count += 2
            else break
        }
        return count
    }

    private fun isBlankOrComment(line: String): Boolean {
        val trimmed = line.trimStart()
        return trimmed.isEmpty() || trimmed.startsWith("#")
    }

    private fun isValidKeyAfterColon(trimmed: String, colonIndex: Int): Boolean {
        if (colonIndex < 0 || colonIndex >= trimmed.length) return false
        if (colonIndex == trimmed.lastIndex) return true
        val next = trimmed[colonIndex + 1]
        return next == ' ' || next == '\t' || next == '#'
    }

    private fun findBlockEnd(lines: List<String>, startIndex: Int, parentIndent: Int): Int {
        var i = startIndex + 1
        while (i < lines.size) {
            val line = lines[i]
            if (!isBlankOrComment(line) && indentOf(line) <= parentIndent) {
                return i
            }
            i++
        }
        return lines.size
    }

    private fun findFirstChildKeyIndent(
        lines: List<String>,
        start: Int,
        end: Int,
        parentIndent: Int
    ): Int? {
        for (i in start until end) {
            val line = lines[i]
            if (!isBlankOrComment(line)) {
                val indent = indentOf(line)
                if (indent > parentIndent) return indent
            }
        }
        return null
    }

    private fun stripInlineComment(value: String): String {
        var inSingle = false
        var inDouble = false
        for (i in value.indices) {
            val ch = value[i]
            when (ch) {
                '\'' -> if (!inDouble) inSingle = !inSingle
                '"' -> if (!inSingle) inDouble = !inDouble
                '#' -> if (!inSingle && !inDouble) {
                    if (i == 0 || value[i - 1].isWhitespace()) {
                        return value.substring(0, i)
                    }
                }
            }
        }
        return value
    }

    private fun extractInlineComment(value: String): String {
        val stripped = stripInlineComment(value)
        return if (stripped.length < value.length) {
            " " + value.substring(stripped.length).trimStart()
        } else {
            ""
        }
    }
}

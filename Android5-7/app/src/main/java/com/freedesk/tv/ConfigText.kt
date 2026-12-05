package com.freedesk.tv

/** TVBox JSONC comments, without changing URL strings, escapes, or line boundaries. */
internal fun configWithoutComments(text: String): String {
    val input = text.removePrefix("\uFEFF")
    val output = StringBuilder(input.length)
    var quoted = false
    var escaped = false
    var index = 0
    while (index < input.length) {
        val char = input[index]
        if (quoted) {
            output.append(char)
            if (escaped) escaped = false
            else if (char == '\\') escaped = true
            else if (char == '"') quoted = false
            index++
        } else if (char == '"') {
            quoted = true
            output.append(char)
            index++
        } else if (char == '/' && input.getOrNull(index + 1) == '/') {
            output.append("  ")
            index += 2
            while (index < input.length && input[index] != '\n' && input[index] != '\r') {
                output.append(' ')
                index++
            }
        } else if (char == '/' && input.getOrNull(index + 1) == '*') {
            output.append("  ")
            index += 2
            while (index < input.length && !(input[index] == '*' && input.getOrNull(index + 1) == '/')) {
                output.append(if (input[index] in "\r\n") input[index] else ' ')
                index++
            }
            require(index < input.length) { "配置中的块注释未闭合" }
            output.append("  ")
            index += 2
        } else {
            output.append(char)
            index++
        }
    }
    return output.toString()
}

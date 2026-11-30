package io.github.stream29.feedreader.shared

object FeedInputValidation {
    /** Checks the ID syntax only. The host must still verify filesystem containment. */
    fun requireValidArticleId(id: String): String {
        require(id.length in 1..255 && id.endsWith(".md")) {
            "Article ID must be a Markdown filename of at most 255 characters"
        }
        require(id == id.trim() && ".." !in id && id.none { it in "/\\:" || it.isISOControl() }) {
            "Article ID must not contain path syntax, control characters, or surrounding whitespace"
        }
        return id
    }

    /** Accepts absolute HTTP(S) URLs with a DNS/IPv4 or bracketed IPv6 host, without user info. */
    fun requireValidExternalUrl(url: String): String {
        val schemeEnd = url.indexOf("://")
        val scheme = if (schemeEnd >= 0) url.substring(0, schemeEnd).lowercase() else ""
        require(scheme == "http" || scheme == "https") { "External URL must use HTTP or HTTPS" }
        require(url.hasValidUrlCharacters()) { "External URL contains forbidden characters or an invalid percent escape" }

        val authority = url.substring(schemeEnd + 3).takeWhile { it !in "/?#" }
        require(isValidAuthority(authority)) { "External URL must have a valid host and optional port" }
        return url
    }

    fun normalizeScrollRatio(ratio: Double): Double {
        require(ratio.isFinite()) { "Scroll ratio must be finite" }
        return ratio.coerceIn(0.0, 1.0)
    }

    fun normalizeFontSizePx(sizePx: Int): Int = sizePx.coerceIn(12, 28)

    fun normalizeLeftPaneWidthDp(widthDp: Int): Int = widthDp.coerceIn(220, 520)

    fun normalizeRightPaneWidthDp(widthDp: Int): Int = widthDp.coerceIn(180, 420)

    fun normalizePreferences(preferences: AppPreferences): AppPreferences = preferences.copy(
        fontSizePx = normalizeFontSizePx(preferences.fontSizePx),
        leftPaneWidthDp = normalizeLeftPaneWidthDp(preferences.leftPaneWidthDp),
        rightPaneWidthDp = normalizeRightPaneWidthDp(preferences.rightPaneWidthDp),
    )

    private fun String.hasValidUrlCharacters(): Boolean = indices.all { index ->
        val char = this[index]
        val allowed = !char.isISOControl() && !char.isWhitespace() && char !in "\\\"<>^`{|}"
        val validEscape = char != '%' || (index < lastIndex - 1 && this[index + 1].isHexDigit() &&
            this[index + 2].isHexDigit())
        allowed && validEscape
    }

    private fun isValidAuthority(authority: String): Boolean {
        if ('@' in authority) return false
        val portSuffix = if (authority.startsWith('[')) {
            val close = authority.indexOf(']')
            if (close < 0 || !isValidIpv6(authority.substring(1, close))) return false
            authority.substring(close + 1)
        } else {
            val host = authority.substringBefore(':')
            if (!isValidDnsName(host)) return false
            authority.substring(host.length)
        }
        if (portSuffix.isEmpty()) return true
        if (!portSuffix.startsWith(':')) return false
        val port = portSuffix.drop(1)
        return port.all { it in '0'..'9' } && (port.toIntOrNull() ?: -1) in 0..65535
    }

    // ASCII DNS labels include punycode for internationalized domain names.
    private fun isValidDnsName(host: String): Boolean {
        val name = host.removeSuffix(".")
        return name.length in 1..253 && name.split('.').all { label ->
            label.length in 1..63 && !label.startsWith('-') && !label.endsWith('-') &&
                label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
        }
    }

    private fun isValidIpv6(host: String): Boolean {
        val compression = host.indexOf("::")
        val groups = if (compression < 0) {
            host.split(':')
        } else {
            val left = host.substring(0, compression)
            val right = host.substring(compression + 2)
            listOf(left, right).filter { it.isNotEmpty() }.flatMap { it.split(':') }
        }
        var count = 0
        for ((index, group) in groups.withIndex()) {
            when {
                group.length in 1..4 && group.all { it.isHexDigit() } -> count++
                index == groups.lastIndex && host.endsWith(group) && isValidIpv4(group) -> count += 2
                else -> return false
            }
        }
        return if (compression < 0) count == 8 else count < 8
    }

    private fun isValidIpv4(value: String): Boolean {
        val octets = value.split('.')
        return octets.size == 4 && octets.all { octet ->
            octet.length in 1..3 && (octet.length == 1 || octet.first() != '0') &&
                octet.all { it in '0'..'9' } && octet.toInt() <= 255
        }
    }

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}

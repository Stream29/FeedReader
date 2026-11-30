package io.github.stream29.feedreader.desktop.host

import io.github.stream29.feedreader.shared.FeedInputValidation.requireValidExternalUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

/** Opens a validated HTTP(S) URL via the system handler, or an injected handler in tests. */
class ExternalUrlLauncher(private val launch: (String) -> Unit = ::launchExternalUrl) {
    suspend fun open(url: String) {
        val validUrl = requireValidExternalUrl(url)
        // Keep normal query separators (`&`), but reject raw command separators and substitutions.
        require(validUrl.none { it in ";$'" } && "&&" !in validUrl) {
            "External URL contains forbidden command characters"
        }
        withContext(Dispatchers.IO) { launch(validUrl) }
    }
}

internal expect fun launchExternalUrl(url: String)
internal expect fun secureRandomBytes(size: Int): ByteArray

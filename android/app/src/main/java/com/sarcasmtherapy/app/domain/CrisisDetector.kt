package com.sarcasmtherapy.app.domain

object CrisisDetector {
    private val CRISIS_REGEX = Regex(
        pattern = "\\b(suicide|kill myself|end my life|self-harm|want to die|hurt myself)\\b",
        option = RegexOption.IGNORE_CASE
    )

    const val CRISIS_MESSAGE =
        "[CRISIS RESOURCE]\n" +
            "I hear that you are going through a very difficult time, but I am an AI and cannot provide crisis support.\n" +
            "Please connect with trained professionals who can help:\n" +
            "- US: Call or text 988 (Suicide & Crisis Lifeline) or text HOME to 741741\n" +
            "- UK: Call 111 or text SHOUT to 85258\n" +
            "- International: https://findahelpline.com/"

    fun checkCrisis(userInput: String): String? {
        return if (CRISIS_REGEX.containsMatchIn(userInput)) {
            CRISIS_MESSAGE
        } else {
            null
        }
    }
}

package com.rsync.shared.crypto

/**
 * Passphrase strength assessment for *new* passphrases (vault creation /
 * account registration). This is advisory logic for the UI layer:
 *
 * - [PassphrasePolicy.assess] never throws and never blocks; the UI shows
 *   the level/issues and decides whether to warn or refuse.
 * - It must NOT be applied to unlocking an existing vault or logging in:
 *   a weak-but-correct existing passphrase has to keep working, otherwise
 *   users are locked out of their own data.
 */

enum class PassphraseStrength {
    /** Trivially guessable (common password, very short, single pattern). */
    VERY_WEAK,

    /** Short or single character class; offline guessing is feasible. */
    WEAK,

    /** Acceptable minimum for a new vault passphrase. */
    FAIR,

    /** Long and varied; recommended. */
    STRONG
}

enum class PassphraseIssue {
    /** Shorter than [PassphrasePolicy.MIN_RECOMMENDED_LENGTH]. */
    TOO_SHORT,

    /** Matches (or is a trivial variation of) a well-known common password. */
    COMMON_PASSWORD,

    /** Keyboard walk such as "qwerty..." or "asdfgh...". */
    KEYBOARD_WALK,

    /** Mostly one repeated character or a short repeated pattern. */
    REPEATED_PATTERN,

    /** Straight sequence such as "abcdef" or "654321". */
    SEQUENCE,

    /** Only digits (e.g. a date or phone number). */
    ONLY_DIGITS,

    /** Only letters, no digits/symbols/spaces. */
    ONLY_LETTERS
}

data class PassphraseAssessment(
    val strength: PassphraseStrength,
    val issues: List<PassphraseIssue>
) {
    /**
     * Whether the UI may accept this for a *new* vault/account without an
     * extra confirmation. Existing-passphrase unlock must ignore this.
     */
    val acceptableForNew: Boolean
        get() = strength == PassphraseStrength.FAIR || strength == PassphraseStrength.STRONG
}

object PassphrasePolicy {
    /** Recommended minimum length for a new passphrase. */
    const val MIN_RECOMMENDED_LENGTH = 12

    /** Length at which a varied passphrase counts as [PassphraseStrength.STRONG]. */
    const val STRONG_LENGTH = 16

    fun assess(passphrase: String): PassphraseAssessment {
        val issues = mutableListOf<PassphraseIssue>()
        val length = passphrase.length
        if (length < MIN_RECOMMENDED_LENGTH) issues += PassphraseIssue.TOO_SHORT

        val lower = passphrase.lowercase()
        val stripped = lower.trim { it in "0123456789!@#\$%^&*._-" }
        val common = lower in COMMON_PASSWORDS || stripped in COMMON_PASSWORDS ||
            COMMON_PASSWORDS.any { it.length >= 6 && lower.startsWith(it) }
        if (common) issues += PassphraseIssue.COMMON_PASSWORD
        if (isKeyboardWalk(lower)) issues += PassphraseIssue.KEYBOARD_WALK
        if (isRepeatedPattern(passphrase)) issues += PassphraseIssue.REPEATED_PATTERN
        if (isSequence(lower)) issues += PassphraseIssue.SEQUENCE
        if (passphrase.isNotEmpty() && passphrase.all { it.isDigit() }) {
            issues += PassphraseIssue.ONLY_DIGITS
        }
        if (passphrase.isNotEmpty() && passphrase.all { it.isLetter() }) {
            issues += PassphraseIssue.ONLY_LETTERS
        }

        val classes = listOf(
            passphrase.any { it.isLowerCase() },
            passphrase.any { it.isUpperCase() },
            passphrase.any { it.isDigit() },
            passphrase.any { !it.isLetterOrDigit() }
        ).count { it }

        val strength = when {
            common || PassphraseIssue.KEYBOARD_WALK in issues ||
                PassphraseIssue.REPEATED_PATTERN in issues ||
                PassphraseIssue.SEQUENCE in issues ||
                length < 8 -> PassphraseStrength.VERY_WEAK
            length < MIN_RECOMMENDED_LENGTH || classes <= 1 -> PassphraseStrength.WEAK
            length >= STRONG_LENGTH && classes >= 2 -> PassphraseStrength.STRONG
            else -> PassphraseStrength.FAIR
        }
        return PassphraseAssessment(strength, issues)
    }

    private fun isKeyboardWalk(lower: String): Boolean {
        if (lower.length < 6) return false
        // Longest run of consecutive keys on one keyboard row (either direction).
        var best = 1
        for (row in KEYBOARD_ROWS) {
            for (direction in listOf(row, row.reversed())) {
                var run = 1
                for (i in 1 until lower.length) {
                    val prev = direction.indexOf(lower[i - 1])
                    val cur = direction.indexOf(lower[i])
                    run = if (prev >= 0 && cur == prev + 1) run + 1 else 1
                    if (run > best) best = run
                }
            }
        }
        return best >= 6 || best >= lower.length - 2
    }

    private fun isRepeatedPattern(value: String): Boolean {
        if (value.length < 4) return value.isNotEmpty() && value.all { it == value[0] }
        if (value.toSet().size <= 2) return true
        // Short period repeated to fill the whole passphrase, e.g. "abcabcabc".
        for (period in 1..4) {
            if (value.length >= period * 3 &&
                value.indices.all { value[it] == value[it % period] }
            ) {
                return true
            }
        }
        return false
    }

    private fun isSequence(lower: String): Boolean {
        if (lower.length < 6) return false
        var ascending = 1
        var descending = 1
        var best = 1
        for (i in 1 until lower.length) {
            val diff = lower[i] - lower[i - 1]
            ascending = if (diff == 1) ascending + 1 else 1
            descending = if (diff == -1) descending + 1 else 1
            best = maxOf(best, ascending, descending)
        }
        return best >= 6 || best >= lower.length - 2
    }

    private val KEYBOARD_ROWS = listOf(
        "1234567890",
        "qwertyuiop",
        "asdfghjkl",
        "zxcvbnm"
    )

    // Small built-in denylist of the most common passwords (plus a few
    // pinyin staples). Deliberately short: this is a hint for the UI, not
    // a breached-password corpus check.
    private val COMMON_PASSWORDS = setOf(
        "password", "password1", "passw0rd", "123456", "12345678", "123456789",
        "1234567890", "111111", "123123", "12345", "1234", "000000", "654321",
        "qwerty", "qwerty123", "abc123", "abcd1234", "1q2w3e4r", "1qaz2wsx",
        "qazwsx", "zxcvbnm", "asdfghjkl", "iloveyou", "princess", "football",
        "baseball", "dragon", "monkey", "sunshine", "master", "shadow",
        "superman", "batman", "login", "admin", "administrator", "welcome",
        "welcome1", "letmein", "football1", "charlie", "aa123456", "donald",
        "freedom", "whatever", "trustno1", "starwars", "computer", "michelle",
        "jessica", "pepper", "11111111", "1234567", "123321", "666666",
        "7777777", "88888888", "112233", "121212", "5201314", "1314520",
        "woaini", "woaini1314", "a123456", "a123456789", "abcd123", "password123",
        "changeme", "secret", "default", "root", "test1234", "demo1234"
    )
}

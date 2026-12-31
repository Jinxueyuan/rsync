package com.rsync.shared

import com.rsync.shared.crypto.Blake2b
import com.rsync.shared.crypto.CryptoException
import com.rsync.shared.crypto.E2eeEngine
import com.rsync.shared.crypto.KeyEnvelopeDto
import com.rsync.shared.crypto.PassphraseIssue
import com.rsync.shared.crypto.PassphrasePolicy
import com.rsync.shared.crypto.PassphraseStrength
import com.rsync.shared.network.StoredTokens
import com.rsync.shared.protocol.AuthRequest
import com.rsync.shared.protocol.AuthResponse
import com.rsync.shared.protocol.RefreshRequest
import com.rsync.shared.protocol.RefreshResponse
import com.rsync.shared.protocol.SyncTokenResponse
import com.rsync.shared.protocol.UserDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** P2: passphrase policy, Windows-safe path normalization, toString redaction. */
class CryptoP2Test {

    @Test
    fun passphraseStrengthLevels() {
        assertEquals(PassphraseStrength.VERY_WEAK, PassphrasePolicy.assess("password").strength)
        assertEquals(PassphraseStrength.VERY_WEAK, PassphrasePolicy.assess("12345678").strength)
        assertEquals(PassphraseStrength.VERY_WEAK, PassphrasePolicy.assess("qwertyuiop").strength)
        assertEquals(PassphraseStrength.VERY_WEAK, PassphrasePolicy.assess("abcabcabcabc").strength)
        assertEquals(PassphraseStrength.VERY_WEAK, PassphrasePolicy.assess("short1!").strength)
        assertEquals(PassphraseStrength.WEAK, PassphrasePolicy.assess("Tr7!kq9z").strength)
        assertEquals(PassphraseStrength.WEAK, PassphrasePolicy.assess("onlyletterslong").strength)
        val fair = PassphrasePolicy.assess("correct-horse-42")
        assertTrue(fair.acceptableForNew, "fair or better: $fair")
        val strong = PassphrasePolicy.assess("Correct-Horse-Battery-42!")
        assertEquals(PassphraseStrength.STRONG, strong.strength)
        assertTrue(strong.acceptableForNew)
        assertFalse(PassphrasePolicy.assess("password123").acceptableForNew)
    }

    @Test
    fun passphraseIssuesReported() {
        val common = PassphrasePolicy.assess("Password1")
        assertTrue(PassphraseIssue.COMMON_PASSWORD in common.issues)
        assertTrue(PassphraseIssue.TOO_SHORT in common.issues)
        val digits = PassphrasePolicy.assess("20261231")
        assertTrue(PassphraseIssue.ONLY_DIGITS in digits.issues)
        val walk = PassphrasePolicy.assess("asdfghjkl9!")
        assertTrue(PassphraseIssue.KEYBOARD_WALK in walk.issues)
        val sequence = PassphrasePolicy.assess("xyzabcdefg")
        assertTrue(PassphraseIssue.SEQUENCE in sequence.issues)
        // A long passphrase that merely contains a common word is not
        // automatically common: only prefix/trivial variations match.
        val phrase = PassphrasePolicy.assess("my-password-is-long-42")
        assertFalse(PassphraseIssue.COMMON_PASSWORD in phrase.issues)
    }

    @Test
    fun normalizePathRejectsWindowsReservedAndAliases() {
        for (bad in listOf(
            "CON", "con.txt", "dir/PRN", "AUX.md", "nul", "COM1", "com9.txt",
            "LPT1", "lpt9.log", "dir/CON .txt".replace(" ", ""), // CON.txt variant
            "file.txt:stream", "C:/windows", "a:b/c",
            "trailingdot.", "dir/trailingdot./file", "trailingspace ",
            "dir/name /file", "ctrl\u0001char", "tab\tchar", "del\u007fchar",
            "new\nline"
        )) {
            assertFailsWith<CryptoException>("path should be rejected: $bad") {
                E2eeEngine.normalizePath(bad)
            }
        }
    }

    @Test
    fun normalizePathAcceptsOrdinaryNames() {
        assertEquals("COM10.txt", E2eeEngine.normalizePath("COM10.txt"))
        assertEquals("console.txt", E2eeEngine.normalizePath("console.txt"))
        assertEquals("contact/concert.txt", E2eeEngine.normalizePath("contact/concert.txt"))
        assertEquals(".hidden/file name.txt", E2eeEngine.normalizePath(".hidden/file name.txt"))
        assertEquals("a.b/c.d/e", E2eeEngine.normalizePath("a.b/c.d/e"))
        assertEquals("auxiliary.txt", E2eeEngine.normalizePath("auxiliary.txt"))
    }

    @Test
    fun blake2bFinishGuard() {
        val hash = Blake2b(32)
        hash.update(byteArrayOf(1, 2, 3))
        hash.finish()
        assertFailsWith<IllegalStateException> { hash.update(byteArrayOf(4)) }
        assertFailsWith<IllegalStateException> { hash.finish() }
    }

    @Test
    fun sensitiveToStringRedacted() {
        val secret = "s3cr3t-value"
        val texts = listOf(
            AuthRequest("a@example.com", secret, secret, "dev_1", "pc", "windows").toString(),
            AuthResponse(UserDto("usr_1", "a@example.com", 1), "ses_1", secret, 900, secret).toString(),
            RefreshRequest(secret).toString(),
            RefreshResponse("ses_1", secret, 900, secret).toString(),
            SyncTokenResponse("vlt_1", secret, 60, 30, "wss://example.com/ws").toString(),
            StoredTokens(secret, secret, "ses_1", "https://example.com").toString(),
            KeyEnvelopeDto(kdfSalt = secret, wrappedVaultKey = secret, wrapNonce = secret).toString()
        )
        for (text in texts) {
            assertFalse(secret in text, "secret leaked in toString: $text")
            assertTrue("***" in text, "redaction marker missing: $text")
        }
    }
}

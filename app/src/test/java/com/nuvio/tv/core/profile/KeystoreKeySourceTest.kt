package com.nuvio.tv.core.profile

import java.security.KeyStoreException
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeystoreKeySourceTest {
    private fun aes(): SecretKey = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
    private val aad = "alias:profile.1".toByteArray()

    @Test
    fun brokenStandardSpecRetriesOnceWithTheSimplifiedSpec() {
        val attempts = mutableListOf<KeyAttempt>()
        val source = KeystoreKeySource(lookup = { null }, generate = { a ->
            attempts += a
            if (a == KeyAttempt.STANDARD) throw ProviderException("standard spec refused") else aes()
        })
        assertTrue("simplified key is used", source.obtain() is KeyOutcome.Ready)
        assertEquals("each spec tried once", listOf(KeyAttempt.STANDARD, KeyAttempt.SIMPLIFIED), attempts)
    }

    @Test
    fun aKeystoreThatAlwaysThrowsDegradesWithoutThrowingAndNeverLoops() {
        var generations = 0
        val source = KeystoreKeySource(lookup = { throw KeyStoreException("no keystore") }, generate = {
            generations++
            throw ProviderException("boom", KeyStoreException("inner"))
        })
        repeat(5) { assertTrue("unavailable, not a crash", source.obtain() is KeyOutcome.Unavailable) }
        assertEquals("two generations in total, however often it is asked", 2, generations)
        val failure = (source.obtain() as KeyOutcome.Unavailable).failure
        assertEquals("ProviderException", failure.errorClass)
        assertEquals(KeystoreStage.GENERATE, failure.stage)
    }

    @Test
    fun existingKeyIsPreferredAndNothingIsGenerated() {
        val existing = aes()
        val source = KeystoreKeySource(lookup = { existing }, generate = { throw ProviderException("must not generate") })
        assertEquals(KeyOutcome.Ready(existing), source.obtain())
    }

    @Test
    fun sealerReportsUnavailableInsteadOfThrowingWhenTheKeyProviderThrows() {
        val sealer = KeystoreSealer(KeystoreKeySource(lookup = { null }, generate = { throw ProviderException("x") }))
        val sealed = sealer.seal(aad, "secret".toByteArray())
        assertTrue("seal degrades", sealed is SealResult.Unavailable)
    }

    @Test
    fun sealerRoundTripsWhenTheKeyWorks() {
        val key = aes()
        val sealer = KeystoreSealer(KeystoreKeySource(lookup = { key }, generate = { throw AssertionError() }))
        val sealed = sealer.seal(aad, "secret".toByteArray()) as SealResult.Sealed
        val opened = sealer.open(aad, sealed.iv, sealed.ciphertext) as OpenResult.Opened
        assertArrayEquals("secret".toByteArray(), opened.plain)
    }

    @Test
    fun wrongAadIsCorruptButADeadKeystoreKeepsTheBytes() {
        val key = aes()
        val sealer = KeystoreSealer(KeystoreKeySource(lookup = { key }, generate = { throw AssertionError() }))
        val sealed = sealer.seal(aad, "secret".toByteArray()) as SealResult.Sealed
        assertEquals("copied to another profile", OpenResult.Corrupt, sealer.open("alias:profile.2".toByteArray(), sealed.iv, sealed.ciphertext))
        val dead = KeystoreSealer(KeystoreKeySource(lookup = { throw KeyStoreException("dead") }, generate = { throw ProviderException("dead") }))
        assertTrue("dead keystore is not 'corrupt': the data must be kept",
            dead.open(aad, sealed.iv, sealed.ciphertext) is OpenResult.KeyUnavailable)
    }

    @Test
    fun aKeyTheCipherRefusesDegradesAndStopsBeingUsed() {
        val key = aes()
        var cipherCalls = 0
        val sealer = KeystoreSealer(KeystoreKeySource(lookup = { key }, generate = { throw AssertionError() }),
            cipherFactory = { cipherCalls++; throw ProviderException("keystore operation failed") })
        assertTrue(sealer.seal(aad, "a".toByteArray()) is SealResult.Unavailable)
        assertTrue(sealer.seal(aad, "b".toByteArray()) is SealResult.Unavailable)
        assertEquals("the broken key is not retried per write", 1, cipherCalls)
    }
}

package com.example.runningapp.hub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientSecretShapeTest {
    private val good = "0123456789abcdef".repeat(4)

    private fun paste(secret: String) = "CF-Access-Client-Id: abc.access\nCF-Access-Client-Secret: $secret"

    @Test
    fun `64 hex characters is the right shape`() {
        assertTrue(looksLikeClientSecret(good))
        assertTrue(looksLikeClientSecret(good.uppercase()))
    }

    @Test
    fun `a stray extra character or a missing one is the wrong shape`() {
        assertFalse(looksLikeClientSecret(good + "a"))
        assertFalse(looksLikeClientSecret(good.dropLast(1)))
        assertFalse(looksLikeClientSecret(""))
    }

    @Test
    fun `a character outside hex is the wrong shape`() {
        assertFalse(looksLikeClientSecret(good.dropLast(1) + "g"))
        assertFalse(looksLikeClientSecret(good.dropLast(1) + "-"))
    }

    @Test
    fun `a good secret is accepted and kept as pasted`() {
        val read = credentialsInput("hub.example.com", paste(good))
        assertEquals(CredentialsInput.Ok(HubCredentials("https://hub.example.com", "abc.access", good)), read)
    }

    @Test
    fun `surrounding spaces around a good secret are ignored`() {
        val read = credentialsInput("hub.example.com", "CF-Access-Client-Id: abc.access\n  CF-Access-Client-Secret:   $good   \n")
        assertEquals(CredentialsInput.Ok(HubCredentials("https://hub.example.com", "abc.access", good)), read)
    }

    @Test
    fun `a bad secret is refused with the plain message`() {
        val expected = CredentialsInput.Invalid("The secret looks wrong: check the paste")
        assertEquals(expected, credentialsInput("hub.example.com", paste(good + "x")))
        assertEquals(expected, credentialsInput("hub.example.com", paste(good.dropLast(3))))
        assertEquals(expected, credentialsInput("hub.example.com", paste(good.dropLast(1) + "!")))
    }
}

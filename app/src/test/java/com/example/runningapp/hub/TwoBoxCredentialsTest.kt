package com.example.runningapp.hub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TwoBoxCredentialsTest {
    private val secret = "Ab3Cd5Ef7G_9".repeat(4) + "Jk2Mn4"
    private val id = "abc123.access"

    private fun ok(address: String, i: String, s: String): HubCredentials {
        val read = credentialsInput(address, i, s)
        assertTrue("expected Ok but got $read", read is CredentialsInput.Ok)
        return (read as CredentialsInput.Ok).credentials
    }

    private fun message(i: String, s: String): String {
        val read = credentialsInput("hub.example.com", i, s)
        assertTrue("expected Invalid but got $read", read is CredentialsInput.Invalid)
        return (read as CredentialsInput.Invalid).message
    }

    @Test
    fun `value only pastes save`() {
        assertEquals(HubCredentials("https://hub.example.com", id, secret), ok("hub.example.com", id, secret))
    }

    @Test
    fun `surrounding spaces and newlines are trimmed`() {
        assertEquals(HubCredentials("https://hub.example.com", id, secret), ok("hub.example.com", "  $id \n", "\t$secret  \n"))
    }

    @Test
    fun `values pasted with the header name lose it`() {
        val c = ok("hub.example.com", "CF-Access-Client-Id: $id", "CF-Access-Client-Secret: $secret")
        assertEquals(id, c.clientId)
        assertEquals(secret, c.clientSecret)
    }

    @Test
    fun `equals form, any case and quotes are stripped`() {
        val c = ok("hub.example.com", "cf-access-client-id = \"$id\"", "CF-ACCESS-CLIENT-SECRET=\"$secret\"")
        assertEquals(id, c.clientId)
        assertEquals(secret, c.clientSecret)
    }

    @Test
    fun `plain quotes around a value are stripped`() {
        val c = ok("hub.example.com", "\"$id\"", "'$secret'")
        assertEquals(id, c.clientId)
        assertEquals(secret, c.clientSecret)
    }

    @Test
    fun `empty id is refused`() {
        assertEquals("Enter the Client ID", message("   ", secret))
        assertEquals("Enter the Client ID", message("CF-Access-Client-Id:", secret))
    }

    @Test
    fun `empty secret is refused`() {
        assertEquals("Enter the Client secret", message(id, ""))
        assertEquals("Enter the Client secret", message(id, "CF-Access-Client-Secret: "))
    }

    @Test
    fun `wrong shaped secret is refused`() {
        assertEquals("The secret looks wrong: check the paste", message(id, secret + "x"))
        assertEquals("The secret looks wrong: check the paste", message(id, secret.dropLast(3)))
        assertEquals("The secret looks wrong: check the paste", message(id, "short"))
    }

    @Test
    fun `bad address is still refused`() {
        assertTrue(credentialsInput("http://hub.example.com", id, secret) is CredentialsInput.Invalid)
        assertTrue(credentialsInput("", id, secret) is CredentialsInput.Invalid)
    }
}

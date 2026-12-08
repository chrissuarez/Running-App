package com.example.runningapp.hub

import android.content.Context
import java.util.Base64

/** Seals and opens a secret with a key the app cannot export (the Android Keystore in the app; see [KeystoreSecretBox]). */
interface SecretBox {
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
}

/**
 * The hub credentials on the phone. The address and client ID are identifiers and kept as they are;
 * the client secret is kept only sealed by [box]. The file is left out of cloud backup and device
 * transfer (res/xml/data_extraction_rules.xml): a sealed secret cannot be opened on another phone anyway.
 */
class CredentialStore(context: Context, private val box: SecretBox) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** The saved credentials, or null when none are saved or the secret can no longer be opened (enter them again). */
    fun load(): HubCredentials? {
        val address = prefs.getString(ADDRESS, null) ?: return null
        val id = prefs.getString(CLIENT_ID, null) ?: return null
        val sealed = prefs.getString(SECRET, null) ?: return null
        val secret = try {
            box.open(Base64.getDecoder().decode(sealed)).decodeToString()
        } catch (e: Exception) {
            return null // a key lost (e.g. data restored onto another phone) or a damaged file
        }
        return HubCredentials(address, id, secret)
    }

    fun save(credentials: HubCredentials) {
        val sealed = Base64.getEncoder().encodeToString(box.seal(credentials.clientSecret.encodeToByteArray()))
        prefs.edit()
            .putString(ADDRESS, credentials.hubAddress)
            .putString(CLIENT_ID, credentials.clientId)
            .putString(SECRET, sealed)
            .commit()
    }

    fun clear() {
        prefs.edit().clear().commit()
    }

    companion object {
        /** The SharedPreferences file name; data_extraction_rules.xml names it as `hub_credentials.xml`. */
        const val FILE = "hub_credentials"
        private const val ADDRESS = "hub_address"
        private const val CLIENT_ID = "client_id"
        private const val SECRET = "client_secret_sealed"
    }
}

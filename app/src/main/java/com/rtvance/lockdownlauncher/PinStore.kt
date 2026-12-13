package com.rtvance.lockdownlauncher

import android.content.Context
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Common shape [PinGate.showPinGate] can gate against — implemented by [PinStore] (the parent
 * PIN) and [ChildPinStore] (added 2026-10-16, a second, independent PIN scoped to cosmetic
 * settings — see that object's own KDoc). Lets [PinGate] stay a single, shared implementation
 * instead of duplicating its dialog logic per PIN, the same "unify, don't duplicate" discipline
 * Stage 29 already applied once for the 3 near-identical PIN dialogs that predated it.
 */
interface PinCredentialStore {
    fun hasPinSet(context: Context): Boolean
    fun setPin(context: Context, plaintextPin: String)
    fun verifyPin(context: Context, plaintextPin: String): Boolean
}

/**
 * Salted-PBKDF2 PIN hash storage, parameterized by which `SharedPreferences` file to use.
 * Extracted 2026-10-16 from what used to be [PinStore]'s only implementation, so [ChildPinStore]
 * (a second, independent PIN) can share the exact same hashing/verification logic instead of a
 * copy-pasted duplicate. Behavior is byte-for-byte unchanged from before this refactor.
 *
 * ## Hashing scheme
 * PBKDF2WithHmacSHA256, a random 16-byte per-store salt, 210,000 iterations (OWASP's current
 * baseline recommendation for PBKDF2-SHA256), deriving a 256-bit key. Format:
 * `"pbkdf2:<iterations>:<saltHex>:<hashHex>"`.
 */
internal class PinHashStore(private val prefsFileName: String) : PinCredentialStore {

    private val keyPinHash = "pin_hash"

    private val algorithm = "PBKDF2WithHmacSHA256"
    private val iterationsDefault = 210_000
    private val saltBytes = 16
    private val keyBits = 256

    override fun hasPinSet(context: Context): Boolean {
        val prefs = context.getSharedPreferences(prefsFileName, Context.MODE_PRIVATE)
        return prefs.contains(keyPinHash)
    }

    override fun setPin(context: Context, plaintextPin: String) {
        val salt = ByteArray(saltBytes).also { SecureRandom().nextBytes(it) }
        val hash = deriveKey(plaintextPin, salt, iterationsDefault)
        val stored = formatStoredValue(iterationsDefault, salt, hash)

        context.getSharedPreferences(prefsFileName, Context.MODE_PRIVATE)
            .edit()
            .putString(keyPinHash, stored)
            .apply()
    }

    override fun verifyPin(context: Context, plaintextPin: String): Boolean {
        val stored = context.getSharedPreferences(prefsFileName, Context.MODE_PRIVATE)
            .getString(keyPinHash, null) ?: return false

        val parsed = parseStoredValue(stored) ?: return false
        val (iterations, salt, expectedHash) = parsed

        // deriveKey (PBEKeySpec) throws IllegalArgumentException for iterations <= 0 or an
        // empty salt -- parseStoredValue's format checks alone don't rule those out. This
        // store's whole contract is "never throw, just fail verification."
        return try {
            val actualHash = deriveKey(plaintextPin, salt, iterations)
            actualHash.contentEquals(expectedHash)
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    private fun deriveKey(plaintextPin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(plaintextPin.toCharArray(), salt, iterations, keyBits)
        val factory = SecretKeyFactory.getInstance(algorithm)
        return factory.generateSecret(spec).encoded
    }

    private fun formatStoredValue(iterations: Int, salt: ByteArray, hash: ByteArray): String {
        return "pbkdf2:$iterations:${salt.toHex()}:${hash.toHex()}"
    }

    private fun parseStoredValue(stored: String): Triple<Int, ByteArray, ByteArray>? {
        val parts = stored.split(":")
        if (parts.size != 4 || parts[0] != "pbkdf2") return null

        val iterations = parts[1].toIntOrNull() ?: return null
        val salt = parts[2].hexToBytesOrNull() ?: return null
        val hash = parts[3].hexToBytesOrNull() ?: return null

        return Triple(iterations, salt, hash)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.hexToBytesOrNull(): ByteArray? {
        if (length % 2 != 0) return null
        return try {
            ByteArray(length / 2) { i -> substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (e: NumberFormatException) {
            null
        }
    }
}

/**
 * The parent PIN hash store, backing the 5-crash failsafe clear screen, app-assignment
 * reassignment, and most of [SettingsActivity]'s PIN-gated options.
 *
 * ## Known gap: "set on first use" bootstrap
 * This system currently has **no PIN provisioning or sync mechanism**. The QR onboarding payload
 * (see [ProvisioningPayload]) does not carry a PIN, and the paired desktop app has not yet
 * implemented PIN sync. [PinGate.showPinGate]'s `allowBootstrap` parameter (added 2026-10-16)
 * closes the worst instance of this gap (a child bootstrapping the PIN themselves via the most
 * dangerous button), but the underlying "no real provisioning" gap remains.
 *
 * ## Changing the PIN
 * Added 2026-10-16, explicit user request: [PermissionsActivity] now has a "Change Parent PIN"
 * option that verifies the CURRENT PIN first, then calls [setPin] with a new one — see
 * `PermissionsActivity.showChangeParentPinFlow()`. This does not replace the bootstrap path
 * (still needed for a PIN that's never been set at all), it adds the missing "I already have a
 * PIN and want a different one" path alongside it.
 */
object PinStore : PinCredentialStore by PinHashStore("pin_store")

/**
 * A second, independent PIN — added 2026-10-16, explicit user design direction: the parent PIN
 * gates genuinely sensitive things (app assignment, Temporarily Disable App Blocking, Device
 * Admin/Accessibility, uninstall protection) and should stay hard to guess/reach. This PIN is
 * deliberately scoped to cosmetic, low-stakes settings the CHILD is allowed to self-serve:
 * Change Background, Change Ringtone, Change Notification Tone. Explicit user framing: "we need
 * a password for the child that allows them to change things like background and ringtone...
 * but apps and other things should not."
 *
 * Completely separate storage/hash from [PinStore] (different `SharedPreferences` file, own
 * salt) — the two are unrelated secrets, not tiers of the same one. A child knowing this PIN
 * gains nothing toward the parent PIN, and vice versa.
 */
object ChildPinStore : PinCredentialStore by PinHashStore("child_pin_store")

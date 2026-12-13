package com.rtvance.lockdownlauncher

import android.content.Context
import java.io.FileNotFoundException

/**
 * On-device store for the current [Whitelist] used by the default-deny engine.
 *
 * Why plain (unencrypted) file storage, unlike [ProvisioningStore]: the GitHub
 * PAT held by [ProvisioningStore] is a secret credential — if leaked, it grants
 * an attacker write access to the family's private monitoring repo/Gist, so it
 * is worth the overhead of Keystore-backed [androidx.security.crypto.EncryptedSharedPreferences].
 * The whitelist, by contrast, is just a list of Android package names and
 * display labels — the same information is already visible to anyone with
 * `adb shell pm list packages` or physical access to the device's app drawer.
 * There is nothing confidential to protect, only integrity/availability to
 * preserve, so a plain private-app file (`context.filesDir`, mode
 * `MODE_PRIVATE`, already sandboxed to this app by Android) is sufficient and
 * avoids unnecessary Keystore/crypto overhead for non-sensitive data.
 *
 * Like [ProvisioningStore], this store must never crash the HOME launcher:
 * this app boots as the device's default HOME activity, so any unhandled
 * exception here would put the device in a boot loop. All failure paths fall
 * back to an empty (i.e. maximally restrictive, default-deny) [Whitelist]
 * instead of propagating exceptions.
 */
object WhitelistStore {

    private const val FILE_NAME = "whitelist.json"
    private const val DEFAULT_ASSET_NAME = "default_whitelist.json"

    /** The empty, maximally restrictive whitelist used as a last-resort fallback. */
    private fun emptyWhitelist(): Whitelist = Whitelist(profileName = "default", apps = emptyList())

    /**
     * Loads the current [Whitelist] from internal storage.
     *
     * On the very first call (no `whitelist.json` yet in [Context.filesDir]),
     * seeds internal storage from the bundled `default_whitelist.json` asset
     * and returns that. On subsequent calls, reads directly from internal
     * storage without touching the asset again.
     *
     * Falls back to an empty [Whitelist] (never throws) if internal storage
     * contains malformed JSON, or if the bundled asset itself is somehow
     * missing or malformed — this is a HOME launcher and cannot afford to
     * crash on boot, so a fail-safe default-deny whitelist is preferable to
     * propagating an exception.
     */
    fun load(context: Context): Whitelist {
        val stored = readFromInternalStorage(context)
        if (stored != null) {
            return stored
        }

        // No valid whitelist in internal storage yet (first run, or the file
        // was deleted/corrupted). Seed from the bundled default asset.
        val seeded = readDefaultAsset(context)
        if (seeded != null) {
            // Persisting the seed is best-effort: if the write fails (disk
            // pressure, IO error), still return the seeded whitelist in memory
            // rather than letting the exception propagate out of load() and
            // crash the HOME launcher. The next load() call will just re-seed.
            try {
                save(context, seeded)
            } catch (e: Exception) {
                // Ignored — see comment above.
            }
            return seeded
        }

        // Defensive fallback: the asset itself is missing/malformed. Should
        // not happen in practice, but a HOME launcher must never crash.
        return emptyWhitelist()
    }

    /**
     * Serializes [whitelist] and writes it to internal storage, overwriting
     * whatever [load] would have previously returned.
     */
    fun save(context: Context, whitelist: Whitelist) {
        val json = serializeWhitelist(whitelist)
        context.openFileOutput(FILE_NAME, Context.MODE_PRIVATE).use { output ->
            output.write(json.toByteArray(Charsets.UTF_8))
        }
    }

    /**
     * Convenience check: true if [packageName] is allowed under the whitelist
     * currently in internal storage (loading the default-seeded whitelist on
     * first call, same as [load]).
     */
    fun isAllowed(context: Context, packageName: String): Boolean {
        return isAllowed(load(context), packageName)
    }

    /**
     * Attempts to read and parse `whitelist.json` from internal storage.
     * Returns null if the file doesn't exist yet or fails to parse, rather
     * than throwing.
     */
    private fun readFromInternalStorage(context: Context): Whitelist? {
        return try {
            val json = context.openFileInput(FILE_NAME).use { input ->
                input.readBytes().toString(Charsets.UTF_8)
            }
            parseWhitelist(json)
        } catch (e: FileNotFoundException) {
            null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Attempts to read and parse the bundled `default_whitelist.json` asset.
     * Returns null if the asset is missing or fails to parse, rather than
     * throwing.
     */
    private fun readDefaultAsset(context: Context): Whitelist? {
        return try {
            val json = context.assets.open(DEFAULT_ASSET_NAME).use { input ->
                input.readBytes().toString(Charsets.UTF_8)
            }
            parseWhitelist(json)
        } catch (e: Exception) {
            null
        }
    }
}

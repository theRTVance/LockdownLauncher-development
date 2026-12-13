package com.rtvance.lockdownlauncher

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Answers "does this device genuinely have working internet right now" — used by
 * [SyncHealthStore]/[MainActivity]'s sync-health escalation ladder to distinguish "we tried to
 * reach GitHub and got a real failure" from "we have no path to try at all" (airplane mode, dead
 * zone). Only the former may ever advance the escalation clock — per explicit user direction,
 * "airplane mode should not make this fail, even if a week goes by."
 *
 * Plain object, not a `MainActivity` method — [SyncHealthStore]'s recording logic and
 * [GistSyncClient]'s background sync calls both need this from non-Activity contexts.
 */
object ConnectivityCheck {

    /**
     * True only if the system reports an active network with confirmed internet reachability
     * ([NetworkCapabilities.NET_CAPABILITY_VALIDATED] — the OS's own "we actually verified this
     * reaches the internet" signal, not just "an interface is up"). Never throws: any failure
     * to query connectivity state is treated as `false` ("connectivity unknown"), which callers
     * must treat the same as "cannot confirm real connectivity" — fails toward NOT advancing the
     * escalation clock, never toward falsely confirming a failure.
     */
    fun hasValidatedInternet(context: Context): Boolean {
        return try {
            val connectivityManager =
                context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return false
            val network = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (e: Exception) {
            false
        }
    }
}

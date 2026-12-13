package com.rtvance.lockdownlauncher

import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * Stage 29 (2026-07-23): the PIN challenge dialog, extracted into one shared helper. Previously
 * duplicated near-identically across [FailsafeActivity] and [AppAssignmentActivity] (each file's
 * own KDoc flagged this: "kept as a separate, duplicated implementation... a follow-up could
 * unify them if a third PIN-gated screen is ever added") — [SettingsActivity] became that third
 * screen, so this is that follow-up. All current call sites route through this instead of
 * keeping their own copies.
 *
 * Same bootstrap-vs-verify branching every prior copy used: if no PIN has ever been set in
 * [store] ([PinCredentialStore.hasPinSet] false), the entered PIN becomes that store's PIN going
 * forward and the gate immediately passes; otherwise the entered PIN must match the stored one.
 *
 * @param store **Changed 2026-10-16, explicit user design direction**: which PIN this gate
 *   checks against. Defaults to [PinStore] (the parent PIN) — every call site written before
 *   this change keeps working unmodified. Pass [ChildPinStore] for the cosmetic-settings PIN
 *   (Change Background/Ringtone/Notification Tone) instead — see that object's own KDoc for why
 *   it's a second, fully independent PIN rather than a tier of the parent one.
 * @param allowBootstrap **Fixed 2026-10-16, real bug from an Opus-assisted review + explicit
 *   user direction** ("I genuinely want 2 pins, but I can't remember 2 pins" — solved without a
 *   second PIN for THIS specific problem, since the actual problem was narrower; the unrelated
 *   child-PIN feature above was a separate, later request): on a freshly-provisioned device with
 *   no PIN set yet, whichever PIN-gated action a person reaches FIRST silently becomes the
 *   permanent PIN — including, previously, [SettingsActivity]'s "Temporarily Disable App
 *   Blocking" toggle itself, meaning a child who taps that one button before the parent ever
 *   sets a real PIN can set it themselves and immediately turn off all blocking. Pass `false`
 *   for any gate dangerous enough that it must never be the FIRST place a PIN gets created
 *   (bootstrapping then fails with a message pointing at a safer entry point instead); every
 *   other call site keeps the default `true`, unchanged.
 */
fun showPinGate(
    activity: AppCompatActivity,
    titleSetRes: Int,
    messageSetRes: Int,
    titleVerifyRes: Int,
    messageVerifyRes: Int,
    onVerified: () -> Unit,
    onCancelledOrFailed: () -> Unit,
    allowBootstrap: Boolean = true,
    store: PinCredentialStore = PinStore
) {
    val noPinSetYet = !store.hasPinSet(activity)

    if (noPinSetYet && !allowBootstrap) {
        Toast.makeText(activity, R.string.pin_gate_bootstrap_disallowed_message, Toast.LENGTH_LONG).show()
        onCancelledOrFailed()
        return
    }

    val isBootstrap = noPinSetYet

    val input = EditText(activity).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
    }

    AlertDialog.Builder(activity)
        .setTitle(if (isBootstrap) titleSetRes else titleVerifyRes)
        .setMessage(if (isBootstrap) messageSetRes else messageVerifyRes)
        .setView(input)
        .setCancelable(false)
        .setPositiveButton(android.R.string.ok) { _, _ ->
            handlePinGateSubmission(activity, store, input.text.toString(), isBootstrap, onVerified, onCancelledOrFailed)
        }
        .setNegativeButton(android.R.string.cancel) { _, _ -> onCancelledOrFailed() }
        .show()
}

private fun handlePinGateSubmission(
    activity: AppCompatActivity,
    store: PinCredentialStore,
    enteredPin: String,
    isBootstrap: Boolean,
    onVerified: () -> Unit,
    onCancelledOrFailed: () -> Unit
) {
    if (enteredPin.length < 4) {
        Toast.makeText(activity, R.string.failsafe_pin_too_short, Toast.LENGTH_SHORT).show()
        onCancelledOrFailed()
        return
    }

    val passed = if (isBootstrap) {
        store.setPin(activity, enteredPin)
        true
    } else {
        store.verifyPin(activity, enteredPin)
    }

    if (!passed) {
        Toast.makeText(activity, R.string.failsafe_pin_wrong, Toast.LENGTH_SHORT).show()
        onCancelledOrFailed()
        return
    }

    onVerified()
}

/**
 * Added 2026-10-16: a dedicated "change the PIN" flow, distinct from [showPinGate]'s
 * bootstrap-vs-verify shape (which only ever sets a PIN when NONE exists yet). This requires a
 * PIN to already exist, verifies the CURRENT one, then prompts for and saves a NEW one —
 * answering the explicit user request "we need to be able to change the pin without setting up
 * new." Works for either [PinStore] or [ChildPinStore] via the same [store] parameter pattern as
 * [showPinGate].
 *
 * If [store] has no PIN set yet at all, this shows a message directing the caller to set one via
 * the normal bootstrap path first (there is nothing to "change" yet) rather than silently doing
 * nothing.
 */
fun showChangePinFlow(
    activity: AppCompatActivity,
    store: PinCredentialStore,
    currentPinTitleRes: Int,
    currentPinMessageRes: Int,
    newPinTitleRes: Int,
    newPinMessageRes: Int,
    onChanged: () -> Unit,
    onCancelledOrFailed: () -> Unit
) {
    if (!store.hasPinSet(activity)) {
        Toast.makeText(activity, R.string.change_pin_none_set_message, Toast.LENGTH_LONG).show()
        onCancelledOrFailed()
        return
    }

    val currentPinInput = EditText(activity).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
    }

    AlertDialog.Builder(activity)
        .setTitle(currentPinTitleRes)
        .setMessage(currentPinMessageRes)
        .setView(currentPinInput)
        .setCancelable(false)
        .setPositiveButton(android.R.string.ok) { _, _ ->
            if (!store.verifyPin(activity, currentPinInput.text.toString())) {
                Toast.makeText(activity, R.string.failsafe_pin_wrong, Toast.LENGTH_SHORT).show()
                onCancelledOrFailed()
                return@setPositiveButton
            }

            val newPinInput = EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            }

            AlertDialog.Builder(activity)
                .setTitle(newPinTitleRes)
                .setMessage(newPinMessageRes)
                .setView(newPinInput)
                .setCancelable(false)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val newPin = newPinInput.text.toString()
                    if (newPin.length < 4) {
                        Toast.makeText(activity, R.string.failsafe_pin_too_short, Toast.LENGTH_SHORT).show()
                        onCancelledOrFailed()
                        return@setPositiveButton
                    }
                    store.setPin(activity, newPin)
                    onChanged()
                }
                .setNegativeButton(android.R.string.cancel) { _, _ -> onCancelledOrFailed() }
                .show()
        }
        .setNegativeButton(android.R.string.cancel) { _, _ -> onCancelledOrFailed() }
        .show()
}

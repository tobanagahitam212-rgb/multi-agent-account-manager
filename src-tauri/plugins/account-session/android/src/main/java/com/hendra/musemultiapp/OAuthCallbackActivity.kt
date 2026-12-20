package com.hendra.musemultiapp

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Deep-link landing for OAuth callbacks that use a custom scheme
 * (cue://, cuedev://, hark-desktop://, musemultiapp://). Most connector
 * callbacks land on an https provider URL (agent.meta.ai / muse.ai)
 * that cannot deep-link into this app; those complete server-side and
 * are picked up by AccountWebActivity's refresh-on-return instead.
 */
class OAuthCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleCallbackIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleCallbackIntent(intent)
    }

    private fun handleCallbackIntent(intent: Intent?) {
        runCatching {
            val callbackUrl = intent?.dataString?.trim().orEmpty()
            if (callbackUrl.isNotEmpty()) {
                AccountSessionCoordinator.emitOAuthCallback(applicationContext, callbackUrl)
            }
            // Prefer returning to the originating account page (arming its
            // connector-status refresh) over the account list, whose
            // CLEAR_TOP launch would pop the account page off the stack
            // and lose the session view the user was connecting from.
            // Record which connector this callback belongs to (when the
            // callback URL names one) so return verification checks that
            // exact connector's status on the originating account.
            val connectorSlug =
                AccountSessionCoordinator.connectorSlugFromCallbackUrl(callbackUrl)
            val returnedToAccount =
                AccountSessionCoordinator.bringAccountActivityToFrontForOAuthReturn(
                    this,
                    connectorSlug,
                )
            if (!returnedToAccount) {
                val pending = AccountSessionCoordinator.loadPendingExternalAuth(this, null)
                if (pending != null) {
                    // Originating account browser died (process/activity
                    // gone): reopen that account in GeckoView, never the
                    // main menu, so connect finishes where it started.
                    startActivity(
                        Intent(this, GeckoAccountActivity::class.java).apply {
                            putExtra(GeckoAccountActivity.EXTRA_UUID, pending.uuid)
                            putExtra(
                                GeckoAccountActivity.EXTRA_ENTRY_URL,
                                pending.returnUrl.ifBlank { "https://muse.ai" },
                            )
                            addFlags(
                                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
                            )
                        },
                    )
                } else packageManager.getLaunchIntentForPackage(packageName)?.apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_NEW_TASK,
                    )
                    startActivity(this)
                }
            }
        }
        finish()
    }
}

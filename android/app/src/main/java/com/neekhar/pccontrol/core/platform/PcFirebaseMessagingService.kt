package com.neekhar.pccontrol.core.platform

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.neekhar.pccontrol.PcControlApp
import com.neekhar.pccontrol.feature.chat.ChatPushPayload
import com.neekhar.pccontrol.feature.expenses.ExpensePushMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * FCM entry point for PC Control.
 *
 * `pc-api` sends data-only messages (`kind`, `id`, `title`, `body`, and optional metadata such as
 * `expires`, `cat`, `image`, `link`, `cam`, `ts`, `chat_*`, `expense_id`), so this service runs in the background
 * as well as the foreground and selects the appropriate notification channel and deep-link action.
 * For `cat="chat"`, it also seeds the local chat cache immediately from structured metadata and
 * runs a bounded background sync before returning so tapping the notification renders the new
 * message at frame 0 (warm resume and cold start alike). Payloads never contain commands or secrets.
 */
class PcFirebaseMessagingService : FirebaseMessagingService() {

  override fun onNewToken(token: String) {
    // Runs on FCM's worker thread; retried on next app launch if offline.
    PushManager.registerTokenBlocking(applicationContext, token)
    try {
      PushManager.onTokenRefreshed?.invoke(token)
    } catch (_: Exception) {
    }
  }

  override fun onMessageReceived(msg: RemoteMessage) {
    val d = msg.data
    val id = d["id"]?.takeIf { it.isNotEmpty() } ?: return
    val title = d["title"].orEmpty()
    val body = d["body"].orEmpty()

    when (d["kind"]) {
      "request" -> {
        val resolvedTitle = title.ifEmpty { "Root approval needed" }
        val expires = d["expires"]?.toLongOrNull() ?: 0L
        PushManager.emitIncoming(PushRouteEvent.RootRequest(id, resolvedTitle, body, expires))
        PcNotifier.showRootRequest(this, id, resolvedTitle, body, expires)
      }

      "result" -> {
        val resolvedTitle = title.ifEmpty { "Command finished" }
        PushManager.emitIncoming(PushRouteEvent.RootResult(id, resolvedTitle, body))
        PcNotifier.showRootResult(this, id, resolvedTitle, body)
      }

      "dismiss" -> {
        PushManager.emitIncoming(PushRouteEvent.RootDismiss(id))
        PcNotifier.dismissRootRequest(this, id)
      }

      "downloads" -> {
        // High-priority push either starts LiveDownloadsService (initial kick) or delivers
        // discrete milestone/completion updates while the screen is off without polling.
        if (d["event"].isNullOrBlank()) {
          PushManager.emitIncoming(PushRouteEvent.DownloadsStarted(id))
        }
        LiveDownloadsController.onFcmEvent(this, d)
      }

      "tv_session" -> {
        // Owned by the standalone Watch app (com.neekhar.watch); ignore safely if delivered here.
      }

      "browser_handoff" -> {
        val handoffId = d["handoff_id"]?.takeIf { it.isNotBlank() } ?: id
        val domain = d["domain"].orEmpty()
        val expiresAt = d["expires_at"]?.toLongOrNull() ?: 0L
        val resolvedTitle = title.ifEmpty { "Browser action needed" }
        val resolvedBody = body.ifEmpty { if (domain.isNotBlank()) domain else "Action needed in browser" }
        PushManager.emitIncoming(
          PushRouteEvent.BrowserHandoff(
            handoffId = handoffId,
            domain = domain,
            title = resolvedTitle,
            body = resolvedBody,
            expiresAt = expiresAt,
          ),
        )
        // Foreground Chat may still be reconnecting or showing another handoff.
        if (!ChatForegroundState.isShowingHandoff(handoffId)) {
          PcNotifier.showBrowserHandoff(
            ctx = this,
            handoffId = handoffId,
            title = resolvedTitle,
            body = resolvedBody,
            expiresAtMs = expiresAt,
          )
        }
      }

      "browser_handoff_dismiss" -> {
        val handoffId = d["handoff_id"]?.takeIf { it.isNotBlank() } ?: id
        PushManager.emitIncoming(PushRouteEvent.BrowserHandoffDismiss(handoffId))
        PcNotifier.dismissBrowserHandoff(this, handoffId)
      }

      "notify" -> {
        val cat = d["cat"]?.takeIf { it.isNotEmpty() }
        val image = d["image"]?.takeIf { it.isNotEmpty() }
        val link = d["link"]?.takeIf { it.isNotEmpty() }
        val cam = d["cam"]?.takeIf { it.isNotEmpty() }
        val ts = d["ts"]?.toLongOrNull()
        val resolvedTitle = title.ifEmpty { "PC Control" }

        PushManager.emitIncoming(
          PushRouteEvent.Notify(
            id = id,
            title = resolvedTitle,
            body = body,
            category = cat,
            imagePath = image,
            link = link,
            cam = cam,
            ts = ts,
          ),
        )

        if (cat == "chat") {
          val chatPayload = ChatPushPayload.fromFcmData(d)
          ChatForegroundState.notifyPush(id, title, body, chatPayload)
          // WhatsApp-style foreground suppression while the Chat screen is actively visible.
          if (ChatForegroundState.visible) return

          val chatRepo = (applicationContext as? PcControlApp)?.container?.chatRepository
          // Stage A (synchronous, zero network wait): seed LocalCache + live ChatRepository flow
          // with the exact server message ID so even an instant tap renders the reply at frame 0.
          if (!chatPayload.isOtaTrigger && chatRepo != null) {
            runCatching { chatRepo.seedFromPush(chatPayload) }
          }

          // Stage B: post the Android notification immediately with zero added latency.
          PcNotifier.showMessage(
            ctx = this,
            id = id,
            title = resolvedTitle,
            body = body,
            category = cat,
            imagePath = image,
            link = link,
            cam = cam,
            ts = ts,
          )

          // Stage C (bounded background pre-sync on FCM's worker thread): fetch the authoritative
          // chat delta + pending inputs while Android keeps the process awake so full markdown,
          // attachments, work-log progress, busy state, and cards are persisted before the tap.
          if (!chatPayload.isOtaTrigger && chatRepo != null) {
            runCatching {
              runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(CHAT_PUSH_PREFETCH_TIMEOUT_MS) {
                  chatRepo.syncFromPush(chatPayload)
                }
              }
            }
          }
          return
        }

        PcNotifier.showMessage(
          ctx = this,
          id = id,
          title = resolvedTitle,
          body = body,
          category = cat,
          imagePath = image,
          link = link,
          cam = cam,
          ts = ts,
          expense = ExpensePushMeta.fromFcmData(d),
        )
      }
    }
  }

  companion object {
    private const val CHAT_PUSH_PREFETCH_TIMEOUT_MS = 5_000L
  }
}

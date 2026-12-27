package com.safemesh.app

import android.app.Application
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.safemesh.app.data.DeviceSyncCoordinator
import com.safemesh.app.fcm.SafeMeshNotificationManager

/**
 * Initializes Firebase, creates the high-priority SOS notification channel,
 * and triggers device-token sync if an authenticated session is already active.
 */
class SafeMeshApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SafeMeshNotificationManager.ensureNotificationChannel(this)
        SafeMeshNotificationManager.ensureSafeTimerChannel(this)

        val firebaseInitialized = runCatching {
            FirebaseApp.initializeApp(this) != null || FirebaseApp.getApps(this).isNotEmpty()
        }.getOrElse { err ->
            Log.e(TAG, "Firebase initialization check failed: ${err.javaClass.simpleName}")
            false
        }

        if (firebaseInitialized) {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (!task.isSuccessful) {
                    Log.w(TAG, "Unable to fetch current FCM token yet")
                    return@addOnCompleteListener
                }
                val token = task.result?.trim().orEmpty()
                if (token.isNotEmpty()) {
                    DeviceSyncCoordinator.syncTokenAsync(applicationContext, token)
                }
            }
        }
    }

    private companion object {
        const val TAG = "SafeMeshApplication"
    }
}

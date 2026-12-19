package com.garathon.flatdroid.ui.theme

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import com.garathon.flatdroid.settings.LiveSettings

/**
 * Reduce motion for Android's window animations between Flatdroid's own screens (Home and the
 * viewer, a shortcut's cover): they switch at once. One place for every activity, through the
 * application's activity callbacks, so a new screen or a new way of opening one is covered too.
 * From Android 14 an activity keeps its own override for opening and closing (set again at each
 * resume, so turning the setting off or on applies at once); before, the pending animation is
 * replaced as an activity is created, comes to the front, or finishes.
 */
object WindowMotion {
    private fun reduced() = LiveSettings.user.value?.reduceMotion == true

    fun track(application: Application) = application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = follow(activity)
        override fun onActivityResumed(activity: Activity) = follow(activity)
        override fun onActivityPaused(activity: Activity) {
            if (activity.isFinishing) noPending(activity)
        }
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    })

    private fun follow(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for (type in listOf(Activity.OVERRIDE_TRANSITION_OPEN, Activity.OVERRIDE_TRANSITION_CLOSE)) {
                if (reduced()) activity.overrideActivityTransition(type, 0, 0) else activity.clearOverrideActivityTransition(type)
            }
        } else {
            noPending(activity)
        }
    }

    /** Before Android 14: the animation about to run (an activity opening, coming back or finishing) is none. */
    private fun noPending(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE || !reduced()) return
        @Suppress("DEPRECATION")
        activity.overridePendingTransition(0, 0)
    }
}

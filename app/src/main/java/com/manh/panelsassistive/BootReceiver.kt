package com.manh.panelsassistive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // After an update, re-send every card so a launcher that cached a
            // "problem loading widget" panel gets fresh RemoteViews at once.
            WidgetLevelObserver.ensure(context.applicationContext)
            GlassWidgets.refreshAll(context.applicationContext)
            if (AppPrefs.statusBarEnabled(context) && Settings.canDrawOverlays(context)) {
                StatusBarService.start(context)
            }
            return
        }
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) {
            return
        }
        // Widgets are re-hosted after a reboot; revive their live level tracking.
        WidgetLevelObserver.ensure(context.applicationContext)
        GlassWidgets.refreshLevelWidgets(context.applicationContext)
        GlassWidgets.refreshMusicWidgets(context.applicationContext)
        if (AppPrefs.startOnBoot(context) &&
            AppPrefs.floatBallEnabled(context) &&
            Settings.canDrawOverlays(context)
        ) {
            FloatBallService.start(context)
        }
        // The status bar chip is a foreground service as well; O.status keeps
        // it alive across reboots, so restore it whenever it is enabled.
        if (AppPrefs.statusBarEnabled(context) && Settings.canDrawOverlays(context)) {
            StatusBarService.start(context)
        }
    }
}

package com.telebox

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class TeleboxPlugin : Plugin() {
    override fun load(context: Context) {
        TeleboxProvider.appContext = context.applicationContext
        MetadataManager.attach(context.applicationContext)
        val provider = TeleboxProvider()
        registerMainAPI(provider)
        provider.startWarmup()
        openSettings = { settingsContext ->
            (settingsContext as? AppCompatActivity)?.let { activity ->
                if (activity.supportFragmentManager.findFragmentByTag("telebox_settings") == null) {
                    TeleboxSettingsFragment().show(activity.supportFragmentManager, "telebox_settings")
                }
            }
        }
    }

    companion object {
        const val PREFS_NAME = "telebox_provider"
        const val KEY_SHARE_URL = "share_url"
        const val KEY_TOKEN = "api_token"
        const val KEY_FOLDER_ID = "folder_id"
        const val KEY_EMAIL = "email"
        const val KEY_PASSWORD = "password"
        const val KEY_WEB_TOKEN = "web_token"
        const val KEY_WEB_TOKEN_ISSUED_AT = "web_token_issued_at"
        const val KEY_SESSION_UID = "session_uid"
        const val KEY_TMDB_KEY = "tmdb_key"
        const val KEY_POSTERS_ENABLED = "posters_enabled"
        const val KEY_RANDOM_ROWS = "random_rows"
    }
}

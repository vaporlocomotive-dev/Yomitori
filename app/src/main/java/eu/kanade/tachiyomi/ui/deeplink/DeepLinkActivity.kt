package eu.kanade.tachiyomi.ui.deeplink

import android.app.Activity
import android.app.SearchManager
import android.content.Intent
import android.os.Bundle
import eu.kanade.tachiyomi.ui.main.MainActivity

class DeepLinkActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        buildForwardRequest(
            action = intent?.action,
            searchQuery = intent?.getStringExtra(SearchManager.QUERY),
            extraText = intent?.getStringExtra(Intent.EXTRA_TEXT),
            intentSearchQuery = intent?.getStringExtra(MainActivity.INTENT_SEARCH_QUERY),
            intentSearchFilter = intent?.getStringExtra(MainActivity.INTENT_SEARCH_FILTER),
        )?.let { request ->
            val forwardIntent = Intent(applicationContext, MainActivity::class.java).apply {
                action = request.action
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                request.stringExtras.forEach { (key, value) ->
                    putExtra(key, value)
                }
            }
            startActivity(forwardIntent)
        }
        finish()
    }

    internal data class ForwardRequest(
        val action: String,
        val stringExtras: Map<String, String> = emptyMap(),
    )

    companion object {
        private const val GMS_SEARCH_ACTION = "com.google.android.gms.actions.SEARCH_ACTION"

        internal fun buildForwardRequest(
            action: String?,
            searchQuery: String? = null,
            extraText: String? = null,
            intentSearchQuery: String? = null,
            intentSearchFilter: String? = null,
        ): ForwardRequest? {
            return when (action) {
                Intent.ACTION_SEARCH, GMS_SEARCH_ACTION -> {
                    val extras = buildMap {
                        searchQuery?.let { put(SearchManager.QUERY, it) }
                        extraText?.let { put(Intent.EXTRA_TEXT, it) }
                    }
                    ForwardRequest(action = action, stringExtras = extras)
                }
                Intent.ACTION_SEND -> {
                    val extras = buildMap {
                        extraText?.let { put(Intent.EXTRA_TEXT, it) }
                    }
                    ForwardRequest(action = action, stringExtras = extras)
                }
                MainActivity.INTENT_SEARCH -> {
                    val extras = buildMap {
                        intentSearchQuery?.let { put(MainActivity.INTENT_SEARCH_QUERY, it) }
                        intentSearchFilter?.let { put(MainActivity.INTENT_SEARCH_FILTER, it) }
                    }
                    ForwardRequest(action = action, stringExtras = extras)
                }
                Intent.ACTION_APPLICATION_PREFERENCES -> ForwardRequest(action = action)
                else -> null
            }
        }
    }
}

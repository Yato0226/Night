package com.animepahe

import android.app.AlertDialog
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.fragment.app.DialogFragment
import com.lagradost.cloudstream3.*
import kotlinx.coroutines.CompletableDeferred

class AnimePaheCfDialog : DialogFragment() {
    var targetUrl: String = ""
    var deferred: CompletableDeferred<String?>? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): android.app.Dialog {
        val ctx = requireContext()
        val wv = WebView(ctx)
        wv.settings.javaScriptEnabled = true
        wv.settings.userAgentString = USER_AGENT
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                val title = view?.title ?: ""
                if (url != targetUrl) return
                if (title.contains("Just a moment") || title.contains("cf-chl")) return
                val cookies = CookieManager.getInstance().getCookie(url ?: targetUrl)
                if (cookies != null && cookies.contains("cf_clearance")) {
                    deferred?.complete(cookies)
                    dismissAllowingStateLoss()
                }
            }
        }
        wv.loadUrl(targetUrl)
        return AlertDialog.Builder(ctx).setView(wv).create()
    }

    override fun onDismiss(dialog: android.content.DialogInterface) {
        super.onDismiss(dialog)
        deferred?.complete(null)
    }

    override fun onDestroy() {
        super.onDestroy()
        // destroy webview if accessible not needed
    }
}